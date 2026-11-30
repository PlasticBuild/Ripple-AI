// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <cstdint>
#include <cstddef>
#include <array>
extern "C" {
int32_t ripple_scenario_abi_v1();
int64_t ripple_scenario_open_v1(const uint16_t*, size_t, const uint16_t*, size_t, int32_t, int32_t, int32_t);
int32_t ripple_scenario_query_v1(int64_t, int32_t);
int32_t ripple_scenario_read_v1(int64_t, int32_t, uint16_t*, size_t);
int32_t ripple_scenario_accept_v1(int64_t, int32_t, const uint16_t*, size_t);
int32_t ripple_scenario_close_v1(int64_t);
}
namespace {
class Text final {
 public:
  Text(JNIEnv* env, jstring value, jsize max): env_(env), value_(value) {
    if (!value_) return;
    length_ = env_->GetStringLength(value_);
    if (env_->ExceptionCheck() || length_ < 0 || length_ > max) return;
    units_ = env_->GetStringChars(value_, nullptr);
  }
  ~Text() { if (units_) env_->ReleaseStringChars(value_, units_); }
  Text(const Text&) = delete; Text& operator=(const Text&) = delete;
  const uint16_t* data() const { return reinterpret_cast<const uint16_t*>(units_); }
  size_t size() const { return static_cast<size_t>(length_); }
 private:
  JNIEnv* env_; jstring value_; jsize length_ = 0; const jchar* units_ = nullptr;
};
static_assert(sizeof(jchar) == sizeof(uint16_t));
}
extern "C" JNIEXPORT jint JNICALL
Java_com_plasticbuild_ripple_LocalScenarioNative_abi(JNIEnv*, jobject) { return ripple_scenario_abi_v1(); }
extern "C" JNIEXPORT jlong JNICALL
Java_com_plasticbuild_ripple_LocalScenarioNative_open(JNIEnv* env, jobject, jstring q, jstring s, jint a, jint r, jint c) {
  const Text question(env,q,768), source(env,s,32768);
  if (env->ExceptionCheck() || !question.data() || !source.data()) return -1;
  return ripple_scenario_open_v1(question.data(),question.size(),source.data(),source.size(),a,r,c);
}
extern "C" JNIEXPORT jint JNICALL
Java_com_plasticbuild_ripple_LocalScenarioNative_query(JNIEnv*, jobject, jlong id, jint field) { return ripple_scenario_query_v1(id,field); }
extern "C" JNIEXPORT jstring JNICALL
Java_com_plasticbuild_ripple_LocalScenarioNative_read(JNIEnv* env, jobject, jlong id, jint kind) {
  // Fixed 32 KiB stack buffer; no throwing allocation or modified UTF-8.
  std::array<uint16_t,16384> out;
  const int32_t n = ripple_scenario_read_v1(id,kind,out.data(),out.size());
  if (n < 0 || n > static_cast<int32_t>(out.size())) return nullptr;
  return env->NewString(reinterpret_cast<const jchar*>(out.data()),n);
}
extern "C" JNIEXPORT jint JNICALL
Java_com_plasticbuild_ripple_LocalScenarioNative_accept(JNIEnv* env, jobject, jlong id, jint seq, jstring value) {
  const Text reply(env,value,8192);
  if (env->ExceptionCheck() || !reply.data()) return -1;
  return ripple_scenario_accept_v1(id,seq,reply.data(),reply.size());
}
extern "C" JNIEXPORT jint JNICALL
Java_com_plasticbuild_ripple_LocalScenarioNative_close(JNIEnv*, jobject, jlong id) { return ripple_scenario_close_v1(id); }
