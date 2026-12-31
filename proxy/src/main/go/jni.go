package main

/*
#cgo LDFLAGS: -llog
#include <android/log.h>
#include <jni.h>
#include <stdlib.h>

static inline const char *tekit_get_string(JNIEnv *env, jstring value) {
	return (*env)->GetStringUTFChars(env, value, NULL);
}

static inline void tekit_release_string(JNIEnv *env, jstring value, const char *chars) {
	(*env)->ReleaseStringUTFChars(env, value, chars);
}

static inline jstring tekit_new_string(JNIEnv *env, const char *chars) {
	return (*env)->NewStringUTF(env, chars);
}

static inline void tekit_log(int priority, const char *message) {
	__android_log_write(priority, "tekit-mihomo", message);
}
*/
import "C"

import (
	"io"
	"strings"
	"unicode/utf16"
	"unicode/utf8"
	"unsafe"

	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/sirupsen/logrus"
)

func main() {}

func init() {
	route.SetEmbedMode(true)
	logrus.SetOutput(io.Discard)
	logrus.AddHook(logcatHook{})
}

//export Java_app_tekit_mihomo_MihomoCore_version
func Java_app_tekit_mihomo_MihomoCore_version(env *C.JNIEnv, receiver C.jobject) C.jstring {
	return javaString(env, constant.Version)
}

//export Java_app_tekit_mihomo_MihomoCore_nativeValidate
func Java_app_tekit_mihomo_MihomoCore_nativeValidate(env *C.JNIEnv, receiver C.jobject, home, profile C.jstring) C.jstring {
	homeDir, ok := goString(env, home)
	if !ok {
		return 0
	}
	profileYAML, ok := goString(env, profile)
	if !ok {
		return 0
	}
	return javaError(env, validate(homeDir, profileYAML))
}

//export Java_app_tekit_mihomo_MihomoCore_nativeStart
func Java_app_tekit_mihomo_MihomoCore_nativeStart(env *C.JNIEnv, receiver C.jobject, home, profile, overrides C.jstring) C.jstring {
	homeDir, ok := goString(env, home)
	if !ok {
		return 0
	}
	profileYAML, ok := goString(env, profile)
	if !ok {
		return 0
	}
	overridesJSON, ok := goString(env, overrides)
	if !ok {
		return 0
	}
	return javaError(env, start(homeDir, profileYAML, overridesJSON))
}

//export Java_app_tekit_mihomo_MihomoCore_hasActiveTun
func Java_app_tekit_mihomo_MihomoCore_hasActiveTun(env *C.JNIEnv, receiver C.jobject, fd C.jint) C.jboolean {
	if hasActiveTun(int(fd)) {
		return C.JNI_TRUE
	}
	return C.JNI_FALSE
}

//export Java_app_tekit_mihomo_MihomoCore_stop
func Java_app_tekit_mihomo_MihomoCore_stop(env *C.JNIEnv, receiver C.jobject) {
	stop()
}

func javaError(env *C.JNIEnv, err error) C.jstring {
	if err == nil {
		return 0
	}
	return javaString(env, err.Error())
}

func goString(env *C.JNIEnv, value C.jstring) (string, bool) {
	chars := C.tekit_get_string(env, value)
	if chars == nil {
		return "", false // JNI has a pending exception.
	}
	input := C.GoString(chars)
	C.tekit_release_string(env, value, chars)
	if utf8.ValidString(input) {
		return input, true
	}

	// JNI encodes NUL as two bytes and supplementary characters as UTF-16 surrogate pairs.
	units := make([]uint16, 0, len(input))
	for len(input) > 0 {
		switch {
		case strings.HasPrefix(input, "\xc0\x80"):
			units = append(units, 0)
			input = input[2:]
		case len(input) >= 3 && input[0] == 0xed && input[1]&0xe0 == 0xa0:
			unit := uint16(input[0]&0x0f)<<12 | uint16(input[1]&0x3f)<<6 | uint16(input[2]&0x3f)
			units = append(units, unit)
			input = input[3:]
		default:
			r, size := utf8.DecodeRuneInString(input)
			units = utf16.AppendRune(units, r)
			input = input[size:]
		}
	}
	return string(utf16.Decode(units)), true
}

func javaString(env *C.JNIEnv, value string) C.jstring {
	var modified strings.Builder
	for _, r := range value {
		switch {
		case r == 0:
			modified.WriteString("\xc0\x80")
		case r > 0xffff:
			high, low := utf16.EncodeRune(r)
			for _, unit := range []rune{high, low} {
				modified.WriteByte(byte(0xe0 | unit>>12))
				modified.WriteByte(byte(0x80 | (unit>>6)&0x3f))
				modified.WriteByte(byte(0x80 | unit&0x3f))
			}
		default:
			modified.WriteRune(r)
		}
	}
	chars := C.CString(modified.String())
	defer C.free(unsafe.Pointer(chars))
	return C.tekit_new_string(env, chars)
}

type logcatHook struct{}

func (logcatHook) Levels() []logrus.Level {
	return logrus.AllLevels
}

func (logcatHook) Fire(entry *logrus.Entry) error {
	priority := C.int(C.ANDROID_LOG_INFO)
	switch entry.Level {
	case logrus.PanicLevel, logrus.FatalLevel, logrus.ErrorLevel:
		priority = C.ANDROID_LOG_ERROR
	case logrus.WarnLevel:
		priority = C.ANDROID_LOG_WARN
	case logrus.DebugLevel, logrus.TraceLevel:
		priority = C.ANDROID_LOG_DEBUG
	}
	message := C.CString(entry.Message)
	defer C.free(unsafe.Pointer(message))
	C.tekit_log(priority, message)
	return nil
}
