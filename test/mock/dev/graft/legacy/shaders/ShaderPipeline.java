package dev.graft.legacy.shaders;

/** TEST MOCK of the shader-pack pipeline (never packaged): always inactive. */
public final class ShaderPipeline {
	public static boolean active;
	public static int mainFb, gbufferFb;

	public static void textureToggled(boolean on) {
	}
}
