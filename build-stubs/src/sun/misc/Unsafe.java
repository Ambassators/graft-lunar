package sun.misc;

/** Compile-time stub only (javac --release 8 hides sun.misc). Never packaged; the real JDK class is used at runtime. */
public final class Unsafe {
	public native Object allocateInstance(Class<?> cls) throws InstantiationException;

	public native int arrayBaseOffset(Class<?> array);

	public native void copyMemory(Object src, long srcOffset, Object dst, long dstOffset, long bytes);
	public native void copyMemory(long src, long dst, long bytes);

	public native void putShort(long address, short v);
}
