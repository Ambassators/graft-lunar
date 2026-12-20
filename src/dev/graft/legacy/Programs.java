package dev.graft.legacy;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * GLSL program objects on Metal (the ARB_shader_objects / GL 2.0 calls OptiFine's shader engine makes), as Graft Shaders'
 * MetalProgram: a linked program is two Metal functions plus a CPU copy of mc_Uniforms. Uniform locations are
 * (member index << 8 | array element); sampler locations are 100000 + binding, and their value is a texture unit.
 */
public final class Programs {
	static final class Shader {
		final int type;
		String source = "";

		Shader(int type) {
			this.type = type;
		}
	}

	static final class Program {
		final int id;
		final List<Shader> shaders = new ArrayList<Shader>();
		final Map<String, Integer> attributes = new HashMap<String, Integer>();
		MetalGlsl.Linked linked;
		boolean ok;
		String log = "";
		long vertexFn, fragmentFn;
		ByteBuffer block;
		long blockAddr;
		/** Shader-pack overrides: blend state (MGL.blendState, 0 = off, -1 = GL state) for all / per attachment, alpha test (-1 = GL state, 0 = off). */
		int blend = -1, alphaFunc = -1;
		int[] attachBlend;
		float alphaRef;
		int[] units;
		/** Offsets of the compatibility members (MetalGlsl.BUILTIN_MEMBERS order), -1 if absent. */
		int[] builtins;
		final HashMap<String, Long> pipelines = new HashMap<String, Long>();

		Program(int id) {
			this.id = id;
		}
	}

	static Program current;
	private static final HashMap<Integer, Object> objects = new HashMap<Integer, Object>();
	private static int next = 1;
	private static final int SAMPLER_BASE = 100000;

	// ---------------------------------------------------------------- objects

	public static int glCreateShaderObjectARB(int type) {
		if (MGL.TR != null) MGL.tr("glCreateShaderObjectARB", type); // lunar-trace
		objects.put(next, new Shader(type));
		return next++;
	}

	public static int glCreateShader(int type) {
		if (MGL.TR != null) MGL.tr("glCreateShader", type); // lunar-trace
		return glCreateShaderObjectARB(type);
	}

	public static int glCreateProgramObjectARB() {
		if (MGL.TR != null) MGL.tr("glCreateProgramObjectARB"); // lunar-trace
		objects.put(next, new Program(next));
		return next++;
	}

	public static int glCreateProgram() {
		if (MGL.TR != null) MGL.tr("glCreateProgram"); // lunar-trace
		return glCreateProgramObjectARB();
	}

	public static void glShaderSourceARB(int shader, CharSequence source) {
		if (MGL.TR != null) MGL.tr("glShaderSourceARB", shader, source); // lunar-trace
		Object o = objects.get(shader);
		if (o instanceof Shader) {
			((Shader)o).source = source.toString();
		}
	}

	public static void glShaderSourceARB(int shader, ByteBuffer source) {
		if (MGL.TR != null) MGL.tr("glShaderSourceARB", shader, source); // lunar-trace
		byte[] b = new byte[source.remaining()];
		source.duplicate().get(b);
		glShaderSourceARB(shader, new String(b, java.nio.charset.StandardCharsets.UTF_8));
	}

	public static void glShaderSource(int shader, CharSequence source) {
		if (MGL.TR != null) MGL.tr("glShaderSource", shader, source); // lunar-trace
		glShaderSourceARB(shader, source);
	}

	public static void glShaderSource(int shader, ByteBuffer source) {
		if (MGL.TR != null) MGL.tr("glShaderSource", shader, source); // lunar-trace
		glShaderSourceARB(shader, source);
	}

	public static void glCompileShaderARB(int shader) {
		if (MGL.TR != null) MGL.tr("glCompileShaderARB", shader); // lunar-trace
	}

	public static void glCompileShader(int shader) {
		if (MGL.TR != null) MGL.tr("glCompileShader", shader); // lunar-trace
	}

	public static void glAttachObjectARB(int program, int shader) {
		if (MGL.TR != null) MGL.tr("glAttachObjectARB", program, shader); // lunar-trace
		Object p = objects.get(program), s = objects.get(shader);
		if (p instanceof Program && s instanceof Shader) {
			((Program)p).shaders.add((Shader)s);
		}
	}

	public static void glAttachShader(int program, int shader) {
		if (MGL.TR != null) MGL.tr("glAttachShader", program, shader); // lunar-trace
		glAttachObjectARB(program, shader);
	}

	public static void glDetachObjectARB(int program, int shader) {
		if (MGL.TR != null) MGL.tr("glDetachObjectARB", program, shader); // lunar-trace
		Object p = objects.get(program), s = objects.get(shader);
		if (p instanceof Program) {
			((Program)p).shaders.remove(s);
		}
	}

	public static void glDetachShader(int program, int shader) {
		if (MGL.TR != null) MGL.tr("glDetachShader", program, shader); // lunar-trace
		glDetachObjectARB(program, shader);
	}

	public static void glDeleteObjectARB(int obj) {
		if (MGL.TR != null) MGL.tr("glDeleteObjectARB", obj); // lunar-trace
		Object o = objects.remove(obj);
		if (o instanceof Program) {
			Program p = (Program)o;
			if (current == p) {
				MGL.flushBatch();
				current = null;
			}
			for (long pipe : p.pipelines.values()) {
				MGL.releaseObject(pipe);
			}
			MGL.releaseObject(p.vertexFn);
			MGL.releaseObject(p.fragmentFn);
		}
	}

	public static void glDeleteShader(int shader) {
		if (MGL.TR != null) MGL.tr("glDeleteShader", shader); // lunar-trace
		glDeleteObjectARB(shader);
	}

	public static void glDeleteProgram(int program) {
		if (MGL.TR != null) MGL.tr("glDeleteProgram", program); // lunar-trace
		glDeleteObjectARB(program);
	}

	public static void glBindAttribLocationARB(int program, int index, CharSequence name) {
		if (MGL.TR != null) MGL.tr("glBindAttribLocationARB", program, index, name); // lunar-trace
		Object p = objects.get(program);
		if (p instanceof Program) {
			((Program)p).attributes.put(name.toString(), index);
		}
	}

	public static void glBindAttribLocation(int program, int index, CharSequence name) {
		if (MGL.TR != null) MGL.tr("glBindAttribLocation", program, index, name); // lunar-trace
		glBindAttribLocationARB(program, index, name);
	}

	public static int glGetAttribLocationARB(int program, CharSequence name) {
		if (MGL.TR != null) MGL.tr("glGetAttribLocationARB", program, name); // lunar-trace
		Object p = objects.get(program);
		Integer i = p instanceof Program ? ((Program)p).attributes.get(name.toString()) : null;
		return i != null ? i : -1;
	}

	public static int glGetAttribLocation(int program, CharSequence name) {
		if (MGL.TR != null) MGL.tr("glGetAttribLocation", program, name); // lunar-trace
		return glGetAttribLocationARB(program, name);
	}

	public static void glLinkProgramARB(int program) {
		if (MGL.TR != null) MGL.tr("glLinkProgramARB", program); // lunar-trace
		Object o = objects.get(program);
		if (!(o instanceof Program)) {
			return;
		}
		Program p = (Program)o;
		p.log = "";
		String vs = null, fs = null;
		for (Shader s : p.shaders) {
			if (s.type == 0x8B31) {
				vs = s.source;
			} else if (s.type == 0x8B30) {
				fs = s.source;
			} else {
				p.log = "Graft: geometry shaders are not supported";
			}
		}
		p.ok = false;
		if (vs == null || fs == null || !p.log.isEmpty()) {
			if (p.log.isEmpty()) {
				p.log = "Graft: a program needs a vertex and a fragment shader";
			}
			return;
		}
		MetalGlsl.Linked l = MetalGlsl.link(vs, fs, p.attributes);
		if (l.error != null) {
			p.log = l.error;
			MGL.LOG.warn("Graft: could not translate a shader program: {}", l.error.length() > 4000 ? l.error.substring(0, 4000) : l.error);
			return;
		}
		long[] fns = compileFunctions(l);
		if (fns == null) {
			p.log = "Graft: Metal rejected the translated shader (see log)";
			return;
		}
		install(p, l, fns[0], fns[1]);
	}

	private static void install(Program p, MetalGlsl.Linked l, long vfn, long ffn) {
		if (p.vertexFn != 0L) { // relink: drop the previous functions and every pipeline built from them
			if (current == p) {
				MGL.flushBatch();
			}
			for (long pipe : p.pipelines.values()) {
				MGL.releaseObject(pipe);
			}
			p.pipelines.clear();
			MGL.releaseObject(p.vertexFn);
			MGL.releaseObject(p.fragmentFn);
			MGL.forgetPipeline();
		}
		p.linked = l;
		p.vertexFn = vfn;
		p.fragmentFn = ffn;
		p.block = ByteBuffer.allocateDirect(Math.max(16, l.blockSize)).order(ByteOrder.nativeOrder());
		p.blockAddr = Objc.address(p.block);
		p.units = new int[l.samplers.size()];
		p.builtins = new int[MetalGlsl.BUILTIN_MEMBERS.length];
		for (int i = 0; i < p.builtins.length; i++) {
			String n = MetalGlsl.BUILTIN_MEMBERS[i][1];
			int br = n.indexOf('[');
			Integer m = l.memberIndex.get(br < 0 ? n : n.substring(0, br));
			p.builtins[i] = m == null ? -1 : l.members.get(m).offset;
		}
		p.ok = true;
		p.log = "";
		if (Integer.getInteger("graft.dumpFrame", -1) >= 0) {
			MGL.LOG.info("Graft: program {} samplers={} block={}", p.id, l.samplers, l.blockSize);
		}
	}

	/** The two Metal functions of a translated program ({vertex, fragment}, retained), or null. Safe off the render thread. */
	public static long[] compileFunctions(MetalGlsl.Linked l) {
		long pool = Objc.objc_autoreleasePoolPush(); // the shader loader thread has no pool of its own
		long vfn, ffn;
		try {
			vfn = MGL.metalFunction(l.vertexMsl, l.vertexEntry);
			ffn = vfn == 0L ? 0L : MGL.metalFunction(l.fragmentMsl, l.fragmentEntry);
		} finally {
			Objc.objc_autoreleasePoolPop(pool);
		}
		if (vfn == 0L || ffn == 0L) {
			MGL.releaseObject(vfn);
			return null;
		}
		return new long[] {vfn, ffn};
	}

	/** A program object for an already translated and compiled program (Graft's own shader-pack pipeline). Returns its id. */
	public static int createProgram(MetalGlsl.Linked l, long[] fns) {
		int id = glCreateProgramObjectARB();
		install((Program)objects.get(id), l, fns[0], fns[1]);
		return id;
	}

	/** Pipeline states built ahead of time (MGL.prewarm on the loader thread) for a program. */
	public static void addPipelines(int program, Map<String, Long> pipelines) {
		Object o = objects.get(program);
		if (o instanceof Program && pipelines != null) {
			((Program)o).pipelines.putAll(pipelines);
		}
	}

	/** Pack blend.<program>[.<buffer>] / alphaTest.<program> overrides (see Program). */
	public static void setOverrides(int program, int blend, int[] attachBlend, int alphaFunc, float alphaRef) {
		Object o = objects.get(program);
		if (o instanceof Program) {
			Program p = (Program)o;
			p.blend = blend;
			p.attachBlend = attachBlend;
			p.alphaFunc = alphaFunc;
			p.alphaRef = alphaRef;
		}
	}

	/** Declared GLSL type of a program's uniform ("float", "ivec2", "mat4", ...; "sampler" for samplers), or null. */
	public static String uniformType(int program, String name) {
		Object o = objects.get(program);
		if (!(o instanceof Program) || !((Program)o).ok) {
			return null;
		}
		MetalGlsl.Linked l = ((Program)o).linked;
		for (String n : new String[] {name, "mc_kw_" + name}) {
			if (l.samplers.contains(n)) {
				return "sampler";
			}
			Integer m = l.memberIndex.get(n);
			if (m != null) {
				return l.members.get(m).type;
			}
		}
		return null;
	}

	public static void glLinkProgram(int program) {
		if (MGL.TR != null) MGL.tr("glLinkProgram", program); // lunar-trace
		glLinkProgramARB(program);
	}

	public static void glValidateProgramARB(int program) {
		if (MGL.TR != null) MGL.tr("glValidateProgramARB", program); // lunar-trace
	}

	public static void glValidateProgram(int program) {
		if (MGL.TR != null) MGL.tr("glValidateProgram", program); // lunar-trace
	}

	public static void glUseProgramObjectARB(int program) {
		if (MGL.TR != null) MGL.tr("glUseProgramObjectARB", program); // lunar-trace
		Object o = objects.get(program);
		Program p = o instanceof Program && ((Program)o).ok ? (Program)o : null;
		if (p != current) {
			MGL.flushBatch();
			current = p;
		}
	}

	public static void glUseProgram(int program) {
		if (MGL.TR != null) MGL.tr("glUseProgram", program); // lunar-trace
		glUseProgramObjectARB(program);
	}

	// ---------------------------------------------------------------- queries

	public static int glGetObjectParameteriARB(int obj, int pname) {
		if (MGL.TR != null) MGL.tr("glGetObjectParameteriARB", obj, pname); // lunar-trace
		Object o = objects.get(obj);
		switch (pname) {
			case 0x8B81: return o instanceof Shader ? 1 : 0; // COMPILE_STATUS: compiled at link time
			case 0x8B82: case 0x8B83: return o instanceof Program && ((Program)o).ok ? 1 : 0; // LINK / VALIDATE_STATUS
			case 0x8B84: { // INFO_LOG_LENGTH
				String log = o instanceof Program ? ((Program)o).log : "";
				return log.isEmpty() ? 0 : log.length() + 1;
			}
			case 0x8B4F: return o instanceof Shader ? ((Shader)o).type : 0x8B40; // OBJECT_TYPE
			default: return 0;
		}
	}

	public static void glGetObjectParameterARB(int obj, int pname, IntBuffer out) {
		if (MGL.TR != null) MGL.tr("glGetObjectParameterARB", obj, pname, out); // lunar-trace
		out.put(out.position(), glGetObjectParameteriARB(obj, pname));
	}

	public static int glGetShaderi(int shader, int pname) {
		if (MGL.TR != null) MGL.tr("glGetShaderi", shader, pname); // lunar-trace
		return glGetObjectParameteriARB(shader, pname);
	}

	public static int glGetProgrami(int program, int pname) {
		if (MGL.TR != null) MGL.tr("glGetProgrami", program, pname); // lunar-trace
		return glGetObjectParameteriARB(program, pname);
	}

	// lunar-compat: GL20.glGetShader / glGetProgram (the IntBuffer forms and LWJGL's deprecated int-returning forms), the
	// same answers as the ...i variants above. params receives one value at its position (position is not moved).
	public static void glGetShader(int shader, int pname, IntBuffer params) {
		if (MGL.TR != null) MGL.tr("glGetShader", shader, pname, params); // lunar-trace
		params.put(params.position(), glGetShaderi(shader, pname));
	}

	public static void glGetProgram(int program, int pname, IntBuffer params) {
		if (MGL.TR != null) MGL.tr("glGetProgram", program, pname, params); // lunar-trace
		params.put(params.position(), glGetProgrami(program, pname));
	}

	public static int glGetShader(int shader, int pname) {
		if (MGL.TR != null) MGL.tr("glGetShader", shader, pname); // lunar-trace
		return glGetShaderi(shader, pname);
	}

	public static int glGetProgram(int program, int pname) {
		if (MGL.TR != null) MGL.tr("glGetProgram", program, pname); // lunar-trace
		return glGetProgrami(program, pname);
	}

	public static String glGetInfoLogARB(int obj, int maxLength) {
		if (MGL.TR != null) MGL.tr("glGetInfoLogARB", obj, maxLength); // lunar-trace
		Object o = objects.get(obj);
		String log = o instanceof Program ? ((Program)o).log : "";
		return log.length() > maxLength ? log.substring(0, maxLength) : log;
	}

	public static void glGetInfoLogARB(int obj, IntBuffer length, ByteBuffer log) {
		if (MGL.TR != null) MGL.tr("glGetInfoLogARB", obj, length, log); // lunar-trace
		byte[] b = glGetInfoLogARB(obj, log.remaining()).getBytes(java.nio.charset.StandardCharsets.UTF_8);
		int n = Math.min(b.length, log.remaining());
		for (int i = 0; i < n; i++) {
			log.put(log.position() + i, b[i]);
		}
		if (length != null) {
			length.put(length.position(), n);
		}
	}

	public static String glGetShaderInfoLog(int shader, int maxLength) {
		if (MGL.TR != null) MGL.tr("glGetShaderInfoLog", shader, maxLength); // lunar-trace
		return glGetInfoLogARB(shader, maxLength);
	}

	public static String glGetProgramInfoLog(int program, int maxLength) {
		if (MGL.TR != null) MGL.tr("glGetProgramInfoLog", program, maxLength); // lunar-trace
		return glGetInfoLogARB(program, maxLength);
	}

	// ---------------------------------------------------------------- uniforms

	public static int glGetUniformLocationARB(int program, CharSequence nameSeq) {
		if (MGL.TR != null) MGL.tr("glGetUniformLocationARB", program, nameSeq); // lunar-trace
		Object o = objects.get(program);
		if (!(o instanceof Program) || !((Program)o).ok) {
			return -1;
		}
		MetalGlsl.Linked l = ((Program)o).linked;
		String name = nameSeq.toString();
		int element = 0, br = name.indexOf('[');
		if (br >= 0) {
			try {
				element = Integer.parseInt(name.substring(br + 1, name.indexOf(']', br)).trim());
			} catch (RuntimeException e) {
				return -1;
			}
			name = name.substring(0, br);
		}
		for (String n : new String[] {name, "mc_kw_" + name}) {
			int s = l.samplers.indexOf(n);
			if (s >= 0) {
				return SAMPLER_BASE + s;
			}
			Integer m = l.memberIndex.get(n);
			if (m != null) {
				return m << 8 | element;
			}
		}
		return -1;
	}

	public static int glGetUniformLocation(int program, CharSequence name) {
		if (MGL.TR != null) MGL.tr("glGetUniformLocation", program, name); // lunar-trace
		return glGetUniformLocationARB(program, name);
	}

	/** Byte offset of a location's element (std140: array elements of 16 bytes, mat4 64, mat3 48), or -1. */
	private static int offset(Program p, int location, int element) {
		MetalGlsl.Member m = p.linked.members.get(location >> 8);
		if (m.offset < 0) {
			return -1;
		}
		int stride = m.type.equals("mat4") ? 64 : m.type.equals("mat3") ? 48 : m.type.equals("mat2") ? 32 : 16;
		int e = (location & 255) + element;
		return m.array > 0 && e < m.array ? m.offset + e * stride : e == 0 ? m.offset : -1;
	}

	private static Program target(int location) {
		Program p = current;
		if (p == null || location < 0) {
			return null;
		}
		MGL.flushBatch();
		if (location >= SAMPLER_BASE) {
			return p;
		}
		return (location >> 8) < p.linked.members.size() ? p : null;
	}

	private static void floats(int location, int components, float... v) {
		Program p = target(location);
		if (p == null || location >= SAMPLER_BASE) {
			return;
		}
		for (int e = 0; e * components < v.length; e++) {
			int at = offset(p, location, e);
			if (at < 0 || at + components * 4 > p.block.capacity()) {
				return;
			}
			for (int c = 0; c < components && e * components + c < v.length; c++) {
				p.block.putFloat(at + c * 4, v[e * components + c]);
			}
		}
	}

	private static void ints(int location, int components, int... v) {
		Program p = target(location);
		if (p == null) {
			return;
		}
		if (location >= SAMPLER_BASE) {
			int s = location - SAMPLER_BASE;
			if (s < p.units.length) {
				p.units[s] = v[0];
			}
			return;
		}
		for (int e = 0; e * components < v.length; e++) {
			int at = offset(p, location, e);
			if (at < 0 || at + components * 4 > p.block.capacity()) {
				return;
			}
			for (int c = 0; c < components && e * components + c < v.length; c++) {
				p.block.putInt(at + c * 4, v[e * components + c]);
			}
		}
	}

	private static float[] read(FloatBuffer b) {
		float[] v = new float[b.remaining()];
		b.duplicate().get(v);
		return v;
	}

	private static int[] read(IntBuffer b) {
		int[] v = new int[b.remaining()];
		b.duplicate().get(v);
		return v;
	}

	/** Byte offset for one non-array uniform value of n components in the current program, or -1 (no allocation: per-draw path). */
	private static int slot(int location, int n) {
		Program p = target(location);
		if (p == null || location >= SAMPLER_BASE) {
			return -1;
		}
		int at = offset(p, location, 0);
		return at < 0 || at + n * 4 > p.block.capacity() ? -1 : at;
	}

	private static void f(int l, int n, float x, float y, float z, float w) {
		int at = slot(l, n);
		if (at >= 0) {
			ByteBuffer b = current.block;
			b.putFloat(at, x);
			if (n > 1) {
				b.putFloat(at + 4, y);
			}
			if (n > 2) {
				b.putFloat(at + 8, z);
			}
			if (n > 3) {
				b.putFloat(at + 12, w);
			}
		}
	}

	private static void i(int l, int n, int x, int y, int z, int w) {
		if (l >= SAMPLER_BASE) { // sampler: its texture unit
			Program p = target(l);
			if (p != null && l - SAMPLER_BASE < p.units.length) {
				p.units[l - SAMPLER_BASE] = x;
			}
			return;
		}
		int at = slot(l, n);
		if (at >= 0) {
			ByteBuffer b = current.block;
			b.putInt(at, x);
			if (n > 1) {
				b.putInt(at + 4, y);
			}
			if (n > 2) {
				b.putInt(at + 8, z);
			}
			if (n > 3) {
				b.putInt(at + 12, w);
			}
		}
	}

	public static void glUniform1fARB(int l, float x) {
		if (MGL.TR != null) MGL.tr("glUniform1fARB", l, x); // lunar-trace
		f(l, 1, x, 0, 0, 0);
	}

	public static void glUniform2fARB(int l, float x, float y) {
		if (MGL.TR != null) MGL.tr("glUniform2fARB", l, x, y); // lunar-trace
		f(l, 2, x, y, 0, 0);
	}

	public static void glUniform3fARB(int l, float x, float y, float z) {
		if (MGL.TR != null) MGL.tr("glUniform3fARB", l, x, y, z); // lunar-trace
		f(l, 3, x, y, z, 0);
	}

	public static void glUniform4fARB(int l, float x, float y, float z, float w) {
		if (MGL.TR != null) MGL.tr("glUniform4fARB", l, x, y, z, w); // lunar-trace
		f(l, 4, x, y, z, w);
	}

	public static void glUniform1iARB(int l, int x) {
		if (MGL.TR != null) MGL.tr("glUniform1iARB", l, x); // lunar-trace
		i(l, 1, x, 0, 0, 0);
	}

	public static void glUniform2iARB(int l, int x, int y) {
		if (MGL.TR != null) MGL.tr("glUniform2iARB", l, x, y); // lunar-trace
		i(l, 2, x, y, 0, 0);
	}

	public static void glUniform3iARB(int l, int x, int y, int z) {
		if (MGL.TR != null) MGL.tr("glUniform3iARB", l, x, y, z); // lunar-trace
		i(l, 3, x, y, z, 0);
	}

	public static void glUniform4iARB(int l, int x, int y, int z, int w) {
		if (MGL.TR != null) MGL.tr("glUniform4iARB", l, x, y, z, w); // lunar-trace
		i(l, 4, x, y, z, w);
	}

	public static void glUniform1ARB(int l, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform1ARB", l, v); // lunar-trace
		floats(l, 1, read(v));
	}

	public static void glUniform2ARB(int l, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform2ARB", l, v); // lunar-trace
		floats(l, 2, read(v));
	}

	public static void glUniform3ARB(int l, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform3ARB", l, v); // lunar-trace
		floats(l, 3, read(v));
	}

	public static void glUniform4ARB(int l, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform4ARB", l, v); // lunar-trace
		floats(l, 4, read(v));
	}

	public static void glUniform1ARB(int l, IntBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform1ARB", l, v); // lunar-trace
		ints(l, 1, read(v));
	}

	public static void glUniform2ARB(int l, IntBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform2ARB", l, v); // lunar-trace
		ints(l, 2, read(v));
	}

	public static void glUniform3ARB(int l, IntBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform3ARB", l, v); // lunar-trace
		ints(l, 3, read(v));
	}

	public static void glUniform4ARB(int l, IntBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform4ARB", l, v); // lunar-trace
		ints(l, 4, read(v));
	}

	public static void glUniformMatrix4ARB(int l, boolean transpose, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniformMatrix4ARB", l, transpose, v); // lunar-trace
		float[] m = read(v);
		Program p = target(l);
		if (p == null || l >= SAMPLER_BASE) {
			return;
		}
		for (int e = 0; e * 16 < m.length; e++) {
			int at = offset(p, l, e);
			if (at < 0) {
				return;
			}
			for (int i = 0; i < 16; i++) {
				p.block.putFloat(at + i * 4, transpose ? m[e * 16 + (i % 4) * 4 + i / 4] : m[e * 16 + i]);
			}
		}
	}

	public static void glUniformMatrix3ARB(int l, boolean transpose, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniformMatrix3ARB", l, transpose, v); // lunar-trace
		float[] m = read(v);
		Program p = target(l);
		if (p == null || l >= SAMPLER_BASE || m.length < 9) {
			return;
		}
		int at = offset(p, l, 0);
		if (at < 0) {
			return;
		}
		for (int c = 0; c < 3; c++) { // std140 mat3: three vec4 columns
			for (int r = 0; r < 3; r++) {
				p.block.putFloat(at + c * 16 + r * 4, transpose ? m[r * 3 + c] : m[c * 3 + r]);
			}
		}
	}

	public static void glUniformMatrix2ARB(int l, boolean transpose, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniformMatrix2ARB", l, transpose, v); // lunar-trace
		float[] m = read(v);
		Program p = target(l);
		if (p == null || l >= SAMPLER_BASE || m.length < 4) {
			return;
		}
		int at = offset(p, l, 0);
		if (at >= 0) {
			for (int c = 0; c < 2; c++) {
				for (int r = 0; r < 2; r++) {
					p.block.putFloat(at + c * 16 + r * 4, transpose ? m[r * 2 + c] : m[c * 2 + r]);
				}
			}
		}
	}

	// GL 2.0 names
	public static void glUniform1f(int l, float x) {
		if (MGL.TR != null) MGL.tr("glUniform1f", l, x); // lunar-trace
		glUniform1fARB(l, x);
	}

	public static void glUniform2f(int l, float x, float y) {
		if (MGL.TR != null) MGL.tr("glUniform2f", l, x, y); // lunar-trace
		glUniform2fARB(l, x, y);
	}

	public static void glUniform3f(int l, float x, float y, float z) {
		if (MGL.TR != null) MGL.tr("glUniform3f", l, x, y, z); // lunar-trace
		glUniform3fARB(l, x, y, z);
	}

	public static void glUniform4f(int l, float x, float y, float z, float w) {
		if (MGL.TR != null) MGL.tr("glUniform4f", l, x, y, z, w); // lunar-trace
		glUniform4fARB(l, x, y, z, w);
	}

	public static void glUniform1i(int l, int x) {
		if (MGL.TR != null) MGL.tr("glUniform1i", l, x); // lunar-trace
		glUniform1iARB(l, x);
	}

	public static void glUniform2i(int l, int x, int y) {
		if (MGL.TR != null) MGL.tr("glUniform2i", l, x, y); // lunar-trace
		glUniform2iARB(l, x, y);
	}

	public static void glUniform3i(int l, int x, int y, int z) {
		if (MGL.TR != null) MGL.tr("glUniform3i", l, x, y, z); // lunar-trace
		glUniform3iARB(l, x, y, z);
	}

	public static void glUniform4i(int l, int x, int y, int z, int w) {
		if (MGL.TR != null) MGL.tr("glUniform4i", l, x, y, z, w); // lunar-trace
		glUniform4iARB(l, x, y, z, w);
	}

	public static void glUniform1(int l, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform1", l, v); // lunar-trace
		glUniform1ARB(l, v);
	}

	public static void glUniform2(int l, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform2", l, v); // lunar-trace
		glUniform2ARB(l, v);
	}

	public static void glUniform3(int l, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform3", l, v); // lunar-trace
		glUniform3ARB(l, v);
	}

	public static void glUniform4(int l, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform4", l, v); // lunar-trace
		glUniform4ARB(l, v);
	}

	public static void glUniform1(int l, IntBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform1", l, v); // lunar-trace
		glUniform1ARB(l, v);
	}

	public static void glUniform2(int l, IntBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform2", l, v); // lunar-trace
		glUniform2ARB(l, v);
	}

	public static void glUniform3(int l, IntBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform3", l, v); // lunar-trace
		glUniform3ARB(l, v);
	}

	public static void glUniform4(int l, IntBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniform4", l, v); // lunar-trace
		glUniform4ARB(l, v);
	}

	public static void glUniformMatrix2(int l, boolean t, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniformMatrix2", l, t, v); // lunar-trace
		glUniformMatrix2ARB(l, t, v);
	}

	public static void glUniformMatrix3(int l, boolean t, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniformMatrix3", l, t, v); // lunar-trace
		glUniformMatrix3ARB(l, t, v);
	}

	public static void glUniformMatrix4(int l, boolean t, FloatBuffer v) {
		if (MGL.TR != null) MGL.tr("glUniformMatrix4", l, t, v); // lunar-trace
		glUniformMatrix4ARB(l, t, v);
	}

	private Programs() {
	}
}
