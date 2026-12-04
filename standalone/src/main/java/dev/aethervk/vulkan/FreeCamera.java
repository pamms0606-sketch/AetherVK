package dev.aethervk.vulkan;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;

/**
 * Free-flying camera for the standalone camera mode (run.sh --camera).
 *
 * Conventions: yaw 0 looks toward -Z, positive yaw turns right; positive pitch looks down
 * (mouse down = look down). Pitch is clamped to +-89 degrees. Movement is horizontal relative to
 * yaw (pitch does not tilt WASD), and up/down moves along world Y.
 *
 * Controls: WASD move, Space up, Left Shift down, Left Ctrl x3 speed. The mouse looks around once
 * captured: click the window to capture it (cursor hidden, raw motion when supported), Esc to
 * release it. Keys are polled once per frame; no GLFW callbacks are installed.
 *
 * AETHERVK_CAMERA_AUTOPILOT=1 replaces the keyboard and mouse with a fixed script and logs the
 * position every second, so a run can be checked from the log alone.
 */
public final class FreeCamera {
    public static final float BASE_SPEED = 5.0f;          // world units per second
    public static final float FAST_MULTIPLIER = 3.0f;
    public static final float MOUSE_DEGREES_PER_PIXEL = 0.1f;
    public static final float MAX_PITCH = 89.0f;
    public static final float MAX_DT = 0.1f;              // seconds; avoids jumps after a stall

    static final boolean AUTOPILOT = "1".equals(System.getenv("AETHERVK_CAMERA_AUTOPILOT"));
    private static final float AUTOPILOT_PHASE_SECONDS = 2.0f;
    private static final float AUTOPILOT_MOUSE_PIXELS_PER_SECOND = 300.0f; // 30 deg/s at 0.1 deg/px

    private static final Vector3f position = new Vector3f(0.0f, 12.0f, 34.0f);
    private static float yaw = 0.0f;     // degrees
    private static float pitch = 20.0f;  // degrees; matches the step 1 view of the grid

    private static boolean captured = false;
    private static double lastCursorX;
    private static double lastCursorY;
    private static boolean escapeWasDown = false;
    private static boolean clickWasDown = false;
    private static boolean hintLogged = false;

    private static long lastNanos = 0L;
    private static float elapsed = 0.0f;
    private static float nextLog = 0.0f;

    /** Movement wanted this frame; each axis is -1, 0 or 1. */
    public record Input(int forward, int right, int up, boolean fast, float mouseDx, float mouseDy) {
        public static final Input NONE = new Input(0, 0, 0, false, 0.0f, 0.0f);
    }

    private FreeCamera() {}

    /** Advances the camera by the time since the previous call. Called once per frame before drawing. */
    public static void tick(Logger logger) {
        if (!VulkanBootstrap.CAMERA_MODE) {
            return;
        }
        long now = System.nanoTime();
        float dt = lastNanos == 0L ? 0.0f : Math.min((now - lastNanos) / 1_000_000_000.0f, MAX_DT);
        lastNanos = now;
        Input input = AUTOPILOT ? autopilotInput(elapsed, dt) : readInput(VulkanBootstrap.window(), logger);
        update(input, dt);
        elapsed += dt;
        if (AUTOPILOT && elapsed >= nextLog) {
            logger.info("[AetherVK] Camera t={}s pos=({}, {}, {}) yaw={} pitch={}",
                    String.format("%.1f", elapsed),
                    String.format("%.2f", position.x), String.format("%.2f", position.y), String.format("%.2f", position.z),
                    String.format("%.1f", yaw), String.format("%.1f", pitch));
            nextLog += 1.0f;
        }
    }

    static void update(Input input, float dt) {
        yaw = wrapDegrees(yaw + input.mouseDx() * MOUSE_DEGREES_PER_PIXEL);
        pitch = Math.max(-MAX_PITCH, Math.min(MAX_PITCH, pitch + input.mouseDy() * MOUSE_DEGREES_PER_PIXEL));

        float speed = BASE_SPEED * (input.fast() ? FAST_MULTIPLIER : 1.0f) * dt;
        double yawRadians = Math.toRadians(yaw);
        float sin = (float) Math.sin(yawRadians);
        float cos = (float) Math.cos(yawRadians);
        // forward = (sin, 0, -cos), right = (cos, 0, sin)
        Vector3f move = new Vector3f(
                input.forward() * sin + input.right() * cos,
                0.0f,
                -input.forward() * cos + input.right() * sin);
        if (move.lengthSquared() > 0.0f) {
            move.normalize(); // diagonal movement is not faster
        }
        move.y = input.up();
        position.fma(speed, move);
    }

    /** Projection * view for the grid shader: Vulkan depth 0..1 and a Y flip (Vulkan clip space points down). */
    static Matrix4f viewProjection(float aspect) {
        return new Matrix4f()
                .scale(1.0f, -1.0f, 1.0f)
                .perspective((float) Math.toRadians(70.0), aspect, 0.1f, 200.0f, true)
                .rotateX((float) Math.toRadians(pitch))
                .rotateY((float) Math.toRadians(yaw))
                .translate(-position.x, -position.y, -position.z);
    }

    /** Polls GLFW: Esc/click toggle mouse capture (on the press edge), WASD/Space/Shift/Ctrl, cursor delta. */
    private static Input readInput(long window, Logger logger) {
        if (window == 0L) {
            return Input.NONE;
        }
        if (!hintLogged) {
            logger.info("[AetherVK] Camera controls: click the window to capture the mouse, Esc to release; "
                    + "WASD move, Space up, Left Shift down, Left Ctrl x3 speed.");
            hintLogged = true;
        }
        boolean escapeDown = GLFW.glfwGetKey(window, GLFW.GLFW_KEY_ESCAPE) == GLFW.GLFW_PRESS;
        if (escapeDown && !escapeWasDown && captured) {
            GLFW.glfwSetInputMode(window, GLFW.GLFW_CURSOR, GLFW.GLFW_CURSOR_NORMAL);
            captured = false;
            logger.info("[AetherVK] Camera: mouse released.");
        }
        escapeWasDown = escapeDown;

        boolean clickDown = GLFW.glfwGetMouseButton(window, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;
        if (clickDown && !clickWasDown && !captured) {
            GLFW.glfwSetInputMode(window, GLFW.GLFW_CURSOR, GLFW.GLFW_CURSOR_DISABLED);
            boolean raw = GLFW.glfwRawMouseMotionSupported();
            if (raw) {
                GLFW.glfwSetInputMode(window, GLFW.GLFW_RAW_MOUSE_MOTION, GLFW.GLFW_TRUE);
            }
            double[] x = new double[1];
            double[] y = new double[1];
            GLFW.glfwGetCursorPos(window, x, y);
            lastCursorX = x[0]; // start the delta here so capturing does not jump the view
            lastCursorY = y[0];
            captured = true;
            logger.info("[AetherVK] Camera: mouse captured (raw motion: {}).", raw);
        }
        clickWasDown = clickDown;

        float mouseDx = 0.0f;
        float mouseDy = 0.0f;
        if (captured) {
            double[] x = new double[1];
            double[] y = new double[1];
            GLFW.glfwGetCursorPos(window, x, y);
            mouseDx = (float) (x[0] - lastCursorX);
            mouseDy = (float) (y[0] - lastCursorY);
            lastCursorX = x[0];
            lastCursorY = y[0];
        }
        int forward = key(window, GLFW.GLFW_KEY_W) - key(window, GLFW.GLFW_KEY_S);
        int right = key(window, GLFW.GLFW_KEY_D) - key(window, GLFW.GLFW_KEY_A);
        int up = key(window, GLFW.GLFW_KEY_SPACE) - key(window, GLFW.GLFW_KEY_LEFT_SHIFT);
        boolean fast = key(window, GLFW.GLFW_KEY_LEFT_CONTROL) == 1;
        return new Input(forward, right, up, fast, mouseDx, mouseDy);
    }

    private static int key(long window, int key) {
        return GLFW.glfwGetKey(window, key) == GLFW.GLFW_PRESS ? 1 : 0;
    }

    /** Fixed script, 2 s per phase, repeated: forward, strafe right, turn right, rise, fast forward, look up. */
    private static Input autopilotInput(float time, float dt) {
        int phase = (int) (time / AUTOPILOT_PHASE_SECONDS) % 6;
        float mouse = AUTOPILOT_MOUSE_PIXELS_PER_SECOND * dt;
        return switch (phase) {
            case 0 -> new Input(1, 0, 0, false, 0.0f, 0.0f);
            case 1 -> new Input(0, 1, 0, false, 0.0f, 0.0f);
            case 2 -> new Input(0, 0, 0, false, mouse, 0.0f);
            case 3 -> new Input(0, 0, 1, false, 0.0f, 0.0f);
            case 4 -> new Input(1, 0, 0, true, 0.0f, 0.0f);
            default -> new Input(0, 0, 0, false, 0.0f, -mouse);
        };
    }

    private static float wrapDegrees(float degrees) {
        float wrapped = degrees % 360.0f;
        return wrapped < 0.0f ? wrapped + 360.0f : wrapped;
    }
}
