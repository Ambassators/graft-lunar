// lunar-beat: a real-time render thread, and when the display showed each frame. A library of its own
// (natives/graftbeat.dylib in the jar, loaded by Beat.java only when switched on): metalbridge.dylib stays as it is.
#import <Metal/Metal.h>
#import <IOKit/ps/IOPowerSources.h>
#import <IOKit/ps/IOPSKeys.h>
#include <jni.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <os/lock.h>
#include <pthread.h>

#define FN(n) JNICALL Java_dev_graft_legacy_Beat_##n

static os_unfair_lock lock = OS_UNFAIR_LOCK_INIT;
static int64_t lastTag = -1, lastShown;

/** Reports this drawable's time on screen as the last one (see shown0) under this tag. */
JNIEXPORT void FN(watch0)(JNIEnv *env, jclass c, jlong drawable, jlong tag) {
	@autoreleasepool {
		[(__bridge id<MTLDrawable>)(void *)drawable addPresentedHandler:^(id<MTLDrawable> d) {
			CFTimeInterval t = d.presentedTime; // 0 = never shown
			if (t <= 0) return;
			os_unfair_lock_lock(&lock);
			lastTag = tag;
			lastShown = (int64_t)(t * 1e9);
			os_unfair_lock_unlock(&lock);
		}];
	}
}

/** out: the last frame reported, its tag (-1 = none) and when it was shown (ns, System.nanoTime's clock). */
JNIEXPORT void FN(shown0)(JNIEnv *env, jclass c, jlongArray out) {
	os_unfair_lock_lock(&lock);
	jlong v[2] = {lastTag, lastShown};
	os_unfair_lock_unlock(&lock);
	(*env)->SetLongArrayRegion(env, out, 0, 2, v);
}

JNIEXPORT jboolean FN(battery0)(JNIEnv *env, jclass c) {
	CFTypeRef info = IOPSCopyPowerSourcesInfo();
	CFStringRef from = info ? IOPSGetProvidingPowerSourceType(info) : NULL;
	jboolean on = from && CFEqual(from, CFSTR(kIOPMBatteryPowerKey));
	if (info) CFRelease(info);
	return on;
}

/** The calling thread gets computeNs of every periodNs ahead of all ordinary threads; period 0 = ordinary again. */
JNIEXPORT jboolean FN(realtime0)(JNIEnv *env, jclass c, jlong periodNs, jlong computeNs, jlong constraintNs) {
	thread_act_t self = pthread_mach_thread_np(pthread_self());
	if (periodNs == 0) {
		thread_standard_policy_data_t p = {0};
		return thread_policy_set(self, THREAD_STANDARD_POLICY, (thread_policy_t)&p, THREAD_STANDARD_POLICY_COUNT) == KERN_SUCCESS;
	}
	mach_timebase_info_data_t tb;
	mach_timebase_info(&tb);
	double k = (double)tb.denom / tb.numer;
	thread_time_constraint_policy_data_t p = {periodNs * k, computeNs * k, constraintNs * k, 1};
	return thread_policy_set(self, THREAD_TIME_CONSTRAINT_POLICY, (thread_policy_t)&p, THREAD_TIME_CONSTRAINT_POLICY_COUNT) == KERN_SUCCESS;
}
