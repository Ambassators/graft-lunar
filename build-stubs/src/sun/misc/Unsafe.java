package sun.misc;

/** Compile-time stub only (javac --release 8 hides sun.misc). Never packaged; the real JDK class is used at runtime. */
public final class Unsafe {
	public native Object allocateInstance(Class<?> cls) throws InstantiationException;
}
