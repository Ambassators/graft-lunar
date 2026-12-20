// lunar-pace (diagnostics only): the display's own report of when a presented drawable appeared on screen.
// Graft's library has no way to pass a block, so this small second library adds one presented handler per drawable
// while a frame-time recording runs. Build: sh tools/build-native.sh
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#include <jni.h>
#include <os/lock.h>

#define RING 16384
static os_unfair_lock lock = OS_UNFAIR_LOCK_INIT;
static int64_t ringTag[RING], ringTime[RING];
static uint64_t head, tail; // written at head, read at tail; entries older than RING are overwritten

JNIEXPORT void JNICALL Java_dev_graft_legacy_Pt_watch(JNIEnv *env, jclass cls, jlong drawable, jlong tag) {
	@autoreleasepool {
		id<MTLDrawable> d = (__bridge id<MTLDrawable>)(void *)drawable;
		if (d == nil || ![d respondsToSelector:@selector(addPresentedHandler:)]) {
			return;
		}
		[d addPresentedHandler:^(id<MTLDrawable> shown) {
			CFTimeInterval t = shown.presentedTime; // seconds on the mach_absolute_time clock; 0 = never shown
			os_unfair_lock_lock(&lock);
			ringTag[head % RING] = tag;
			ringTime[head % RING] = t <= 0 ? -1 : (int64_t)(t * 1e9);
			head++;
			if (head - tail > RING) {
				tail = head - RING;
			}
			os_unfair_lock_unlock(&lock);
		}];
	}
}

// Copies unread (tag, nanoseconds) pairs into out; returns the number of pairs.
JNIEXPORT jint JNICALL Java_dev_graft_legacy_Pt_drain(JNIEnv *env, jclass cls, jlongArray out) {
	jsize cap = (*env)->GetArrayLength(env, out) / 2;
	jint n = 0;
	jlong pair[2];
	while (n < cap) {
		os_unfair_lock_lock(&lock);
		if (tail == head) {
			os_unfair_lock_unlock(&lock);
			break;
		}
		pair[0] = ringTag[tail % RING];
		pair[1] = ringTime[tail % RING];
		tail++;
		os_unfair_lock_unlock(&lock);
		(*env)->SetLongArrayRegion(env, out, n * 2, 2, pair);
		n++;
	}
	return n;
}
