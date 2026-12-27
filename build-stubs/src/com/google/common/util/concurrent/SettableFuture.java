package com.google.common.util.concurrent;

/** Compile-time shape of the Guava class; never packaged. */
public class SettableFuture<V> implements ListenableFuture<V> {
	public static <V> SettableFuture<V> create() {
		return null;
	}

	public boolean isCancelled() {
		return false;
	}

	public boolean set(V value) {
		return false;
	}
}
