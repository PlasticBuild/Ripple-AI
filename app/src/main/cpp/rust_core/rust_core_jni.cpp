// GPL-3.0-or-later. No I/O, logging, retained strings or Android owner references.
#include <jni.h>
#include <cstddef>
#include <cstdint>

extern "C" {
int32_t ripple_core_abi_version();
int32_t ripple_core_plan_v1(int32_t, int32_t, int32_t, int32_t, int32_t);
int32_t ripple_core_acceptable_utf16(const uint16_t *, size_t);
int32_t ripple_core_deterministic_utf16(const uint16_t *, size_t, uint8_t);
int32_t ripple_core_decode_utf16(const uint16_t *, size_t);
}

namespace {
// GetStringChars preserves UTF-16 code units, unlike modified-UTF-8 JNI APIs.
// Rust validates surrogate pairing; this owner always releases the same borrow.
class BorrowedUtf16 final {
 public:
  BorrowedUtf16(JNIEnv *env, jstring text, jsize maximum) : env_(env), text_(text) {
    if (!text_) return;
    length_ = env_->GetStringLength(text_);
    if (env_->ExceptionCheck() || length_ < 0 || length_ > maximum) return;
    units_ = env_->GetStringChars(text_, nullptr);
  }
  ~BorrowedUtf16() { if (units_) env_->ReleaseStringChars(text_, units_); }
  BorrowedUtf16(const BorrowedUtf16 &) = delete;
  BorrowedUtf16 &operator=(const BorrowedUtf16 &) = delete;
  const uint16_t *data() const { return reinterpret_cast<const uint16_t *>(units_); }
  size_t size() const { return static_cast<size_t>(length_); }
 private:
  JNIEnv *env_;
  jstring text_;
  const jchar *units_ = nullptr;
  jsize length_ = 0;
};
static_assert(sizeof(jchar) == sizeof(uint16_t));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_plasticbuild_ripple_RustCoreNative_abiVersion(JNIEnv *, jobject) {
  return ripple_core_abi_version();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_plasticbuild_ripple_RustCoreNative_acceptable(JNIEnv *env, jobject, jstring text) {
  const BorrowedUtf16 borrowed(env, text, 4096);
  return borrowed.data() ? ripple_core_acceptable_utf16(borrowed.data(), borrowed.size()) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_plasticbuild_ripple_RustCoreNative_deterministic(JNIEnv *env, jobject, jstring text, jboolean history) {
  if (history != JNI_FALSE && history != JNI_TRUE) return 0;
  const BorrowedUtf16 borrowed(env, text, 4096);
  return borrowed.data() ? ripple_core_deterministic_utf16(borrowed.data(), borrowed.size(), history) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_plasticbuild_ripple_RustCoreNative_decode(JNIEnv *env, jobject, jstring text) {
  const BorrowedUtf16 borrowed(env, text, 96);
  return borrowed.data() ? ripple_core_decode_utf16(borrowed.data(), borrowed.size()) : 0;
}

// Pure closed integers only. Rust validates every code and reserved bit.
extern "C" JNIEXPORT jint JNICALL
Java_com_plasticbuild_ripple_RustCoreNative_planV1(JNIEnv *, jobject, jint mode, jint role,
    jint scopeFlags, jint decisionCode, jint availabilityFlags) {
  return ripple_core_plan_v1(mode, role, scopeFlags, decisionCode, availabilityFlags);
}
