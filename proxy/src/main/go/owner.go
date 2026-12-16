package main

/*
#include <jni.h>
#include <stdlib.h>
#include <string.h>

static JavaVM *tekit_vm;
static jclass tekit_core_class;
static jmethodID tekit_resolve_package_method;

static inline int tekit_owner_init(JNIEnv *env, jobject receiver) {
	if ((*env)->GetJavaVM(env, &tekit_vm) != JNI_OK) {
		return 0;
	}
	jclass local = (*env)->GetObjectClass(env, receiver);
	tekit_core_class = (*env)->NewGlobalRef(env, local);
	(*env)->DeleteLocalRef(env, local);
	tekit_resolve_package_method = (*env)->GetStaticMethodID(env, tekit_core_class, "resolvePackage",
		"(ILjava/lang/String;ILjava/lang/String;ILjava/lang/String;)Ljava/lang/String;");
	return tekit_resolve_package_method != NULL;
}

// Returns a malloc'ed name, or NULL when the owner is unknown. Kernel goroutines run on threads the
// JVM has not seen, so the call attaches the thread for its duration.
static inline char *tekit_resolve_package(int protocol, const char *source, int sourcePort,
		const char *target, int targetPort, const char *inbound) {
	if (tekit_resolve_package_method == NULL) {
		return NULL;
	}
	JNIEnv *env;
	int attached = 0;
	jint status = (*tekit_vm)->GetEnv(tekit_vm, (void **)&env, JNI_VERSION_1_6);
	if (status == JNI_EDETACHED) {
		if ((*tekit_vm)->AttachCurrentThread(tekit_vm, &env, NULL) != JNI_OK) {
			return NULL;
		}
		attached = 1;
	} else if (status != JNI_OK) {
		return NULL;
	}
	char *result = NULL;
	jstring sourceString = (*env)->NewStringUTF(env, source);
	jstring targetString = (*env)->NewStringUTF(env, target);
	jstring inboundString = (*env)->NewStringUTF(env, inbound);
	if (sourceString != NULL && targetString != NULL && inboundString != NULL) {
		jstring name = (jstring)(*env)->CallStaticObjectMethod(env, tekit_core_class,
			tekit_resolve_package_method, protocol, sourceString, sourcePort, targetString, targetPort, inboundString);
		if (!(*env)->ExceptionCheck(env) && name != NULL) {
			const char *chars = (*env)->GetStringUTFChars(env, name, NULL);
			if (chars != NULL) {
				result = strdup(chars);
				(*env)->ReleaseStringUTFChars(env, name, chars);
			}
			(*env)->DeleteLocalRef(env, name);
		}
	}
	if ((*env)->ExceptionCheck(env)) {
		(*env)->ExceptionClear(env);
	}
	if (sourceString != NULL) {
		(*env)->DeleteLocalRef(env, sourceString);
	}
	if (targetString != NULL) {
		(*env)->DeleteLocalRef(env, targetString);
	}
	if (inboundString != NULL) {
		(*env)->DeleteLocalRef(env, inboundString);
	}
	if (attached) {
		(*tekit_vm)->DetachCurrentThread(tekit_vm);
	}
	return result;
}
*/
import "C"

import (
	"net"
	"net/netip"
	"unsafe"

	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/constant"
)

const (
	protocolTCP = 6
	protocolUDP = 17
)

//export Java_app_tekit_mihomo_MihomoCore_nativeInit
func Java_app_tekit_mihomo_MihomoCore_nativeInit(env *C.JNIEnv, receiver C.jobject) C.jboolean {
	if C.tekit_owner_init(env, receiver) == 0 {
		return C.JNI_FALSE
	}
	process.DefaultPackageNameResolver = resolvePackage
	return C.JNI_TRUE
}

// resolvePackage names the app that owns a connection for PROCESS-NAME rules. The kernel matches
// rules before it dials, so the owner's socket is still open while Kotlin looks it up.
func resolvePackage(metadata *constant.Metadata) (string, error) {
	protocol := protocolTCP
	if metadata.NetWork == constant.UDP {
		protocol = protocolUDP
	}
	source, ok := socketAddress(metadata.RawSrcAddr, metadata.SrcIP, metadata.SrcPort)
	if !ok {
		return "", process.ErrNotFound
	}
	target, ok := socketAddress(metadata.RawDstAddr, metadata.DstIP, metadata.DstPort)
	if !ok {
		target = netip.AddrPortFrom(netip.IPv4Unspecified(), 0)
	}
	sourceIP := C.CString(source.Addr().Unmap().String())
	defer C.free(unsafe.Pointer(sourceIP))
	targetIP := C.CString(target.Addr().Unmap().String())
	defer C.free(unsafe.Pointer(targetIP))
	inbound := C.CString(metadata.InName)
	defer C.free(unsafe.Pointer(inbound))
	name := C.tekit_resolve_package(C.int(protocol), sourceIP, C.int(source.Port()), targetIP, C.int(target.Port()), inbound)
	if name == nil {
		return "", process.ErrNotFound
	}
	defer C.free(unsafe.Pointer(name))
	return C.GoString(name), nil
}

// socketAddress prefers the address the TUN stack saw: the fake-IP lookup clears the metadata's
// destination IP, but the app's socket is connected to the fake IP.
func socketAddress(raw net.Addr, ip netip.Addr, port uint16) (netip.AddrPort, bool) {
	switch address := raw.(type) {
	case *net.TCPAddr:
		return address.AddrPort(), true
	case *net.UDPAddr:
		return address.AddrPort(), true
	}
	if ip.IsValid() {
		return netip.AddrPortFrom(ip, port), true
	}
	return netip.AddrPort{}, false
}
