// Native loops added for speed, and the cursor fix (no reference counting of their own: built without ARC). Everything here
// has a fallback in Java, so an older metalbridge.dylib still works.
#import <Metal/Metal.h>
#include <dlfcn.h>
#include <jni.h>
#include <objc/runtime.h>
#include <pthread.h>
#include <stdlib.h>

#define FN(name) JNICALL Java_dev_graft_legacy_Objc_##name

// lunar-prio: HotSpot leaves every Java thread at the default priority (31) on macOS, whatever Thread.setPriority says.
JNIEXPORT jboolean FN(threadPriority)(JNIEnv *e, jclass c, jint priority) {
	struct sched_param p = {.sched_priority = priority > 0 ? priority : 31};
	return pthread_setschedparam(pthread_self(), priority > 0 ? SCHED_RR : SCHED_OTHER, &p) == 0;
}

// Chunk draws (ChunkArena.java, MGL.drawTerrain). The arrays are copied out instead of pinned: a pinned array holds up
// the garbage collector, and a few ten KB of copying is about a microsecond. Render thread only.
JNIEXPORT void FN(drawChunks)(JNIEnv *e, jclass c, jlong enc, jlongArray bufs, jintArray counts, jfloatArray offs, jint n, jlong offsDst,
		jlongArray arenas, jlong idx, jint stride, jboolean offsetBinds) {
	if (n <= 0) {
		return;
	}
	static jlong *b, *ar;
	static jint *cnt;
	static jint cap, arCap;
	if (cap < n) {
		cap = n + 1024;
		b = realloc(b, cap * sizeof *b);
		cnt = realloc(cnt, cap * sizeof *cnt);
	}
	jint na = arenas ? (*e)->GetArrayLength(e, arenas) : 0;
	if (arCap < na) {
		arCap = na + 16;
		ar = realloc(ar, arCap * sizeof *ar);
	}
	(*e)->GetFloatArrayRegion(e, offs, 0, n * 4, (jfloat *)offsDst);
	(*e)->GetLongArrayRegion(e, bufs, 0, n, b);
	(*e)->GetIntArrayRegion(e, counts, 0, n, cnt);
	if (na) {
		(*e)->GetLongArrayRegion(e, arenas, 0, na, ar);
	}
	if ((*e)->ExceptionCheck(e)) {
		return;
	}
	SEL bindSel = @selector(setVertexBuffer:offset:atIndex:), offSel = @selector(setVertexBufferOffset:atIndex:),
		drawSel = @selector(drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:instanceCount:baseVertex:baseInstance:);
	void (*bind)(id, SEL, id, NSUInteger, NSUInteger) = (void *)[(id)enc methodForSelector:bindSel];
	void (*setOff)(id, SEL, NSUInteger, NSUInteger) = (void *)[(id)enc methodForSelector:offSel];
	void (*draw)(id, SEL, NSUInteger, NSUInteger, NSUInteger, id, NSUInteger, NSUInteger, NSInteger, NSUInteger) =
		(void *)[(id)enc methodForSelector:drawSel];
	jlong bound = 0, boundOff = 0;
	for (jint i = 0; i < n; i++) {
		jlong buf = b[i], off = 0, base = 0;
		NSUInteger indices = cnt[i] / 4 * 6;
		if (buf < 0) {
			off = (buf & 0xFFFFF) * 112;
			buf = ar[buf >> 20 & 0xFFFF];
			if (!offsetBinds) {
				base = off / stride;
				off = 0;
			}
		}
		if (indices == 0) {
			continue;
		}
		if (buf != bound) {
			bind((id)enc, bindSel, (id)buf, off, 1);
		} else if (off != boundOff) {
			setOff((id)enc, offSel, off, 1);
		}
		bound = buf;
		boundOff = off;
		draw((id)enc, drawSel, MTLPrimitiveTypeTriangle, indices, MTLIndexTypeUInt32, (id)idx, 0, 1, base, i);
	}
}

// lunar-cursor: Lunar's libWebOSR-Binding swaps +[NSCursor hide] and +[NSCursor unhide] for its own, which only take a note
// while its web UI sets the pointer ("hide_override" and "unhide_override" are then AppKit's). It means to catch up once
// the UI is done, but is still swallowing calls at that point. An unhide lost that way left the pointer hidden in every
// screen from then on. So the window's calls go to AppKit whatever the web UI does; Lunar's own stay as they were.
static IMP appKitHide, appKitUnhide;
static void *lunarImage;

static void *imageOf(const void *code) {
	Dl_info i;
	return dladdr(code, &i) ? i.dli_fbase : NULL;
}

static void cursorHide(id self, SEL s) {
	if (imageOf(__builtin_return_address(0)) != lunarImage) {
		((void (*)(id, SEL))appKitHide)(self, s);
	}
}

static void cursorUnhide(id self, SEL s) {
	if (imageOf(__builtin_return_address(0)) != lunarImage) {
		((void (*)(id, SEL))appKitUnhide)(self, s);
	}
}

// False = Lunar's library is not there (yet).
JNIEXPORT jboolean FN(cursorHook)(JNIEnv *e, jclass c) {
	if (appKitHide) {
		return true;
	}
	Class cursor = objc_getClass("NSCursor");
	Method hide = class_getClassMethod(cursor, sel_registerName("hide")), unhide = class_getClassMethod(cursor, sel_registerName("unhide")),
		realHide = class_getClassMethod(cursor, sel_registerName("hide_override")),
		realUnhide = class_getClassMethod(cursor, sel_registerName("unhide_override"));
	if (!hide || !unhide || !realHide || !realUnhide) {
		return false;
	}
	lunarImage = imageOf((void *)method_getImplementation(hide));
	appKitUnhide = method_getImplementation(realUnhide);
	appKitHide = method_getImplementation(realHide);
	method_setImplementation(hide, (IMP)cursorHide);
	method_setImplementation(unhide, (IMP)cursorUnhide);
	return true;
}
