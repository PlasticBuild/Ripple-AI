// GPL-3.0-or-later. Bounded synchronous copies; no Critical pins, I/O or logging.
#include <jni.h>
#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <new>
#include <vector>

extern "C" {
int32_t ripple_image_median_argb_tile(const uint32_t *,size_t,size_t,size_t,size_t,uint32_t *,size_t);
int32_t ripple_image_white_rgb(const uint32_t *,size_t,uint8_t *,size_t);
}
namespace {
constexpr int kSide=4096, kPixels=4194304, kMedianRows=16, kRgbPixels=kSide*32;
void allocationFailure(JNIEnv *env) {
  jclass type=env->FindClass("java/lang/OutOfMemoryError");
  if (type) {env->ThrowNew(type,"Image kernel scratch allocation failed");env->DeleteLocalRef(type);}
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_plasticbuild_ripple_RustImageNative_medianRows(JNIEnv *env,jobject,jintArray input,
    jint width,jint height,jint start,jint rows,jintArray output) {
  const int64_t pixels=static_cast<int64_t>(width)*height;
  if (!input || !output || width<1 || width>kSide || height<1 || height>kSide ||
      pixels<1 || pixels>kPixels || rows<1 || rows>kMedianRows || start<0 ||
      static_cast<int64_t>(start)+rows>height || env->IsSameObject(input,output)) return JNI_FALSE;
  if (env->GetArrayLength(input)!=pixels || env->GetArrayLength(output)!=pixels || env->ExceptionCheck()) return JNI_FALSE;
  const int top=std::max(0,start-1),bottom=std::min(height,start+rows+1);
  try {
    std::vector<uint32_t> source(static_cast<size_t>(bottom-top)*width);
    std::vector<uint32_t> result(static_cast<size_t>(rows)*width);
    env->GetIntArrayRegion(input,top*width,static_cast<jsize>(source.size()),reinterpret_cast<jint *>(source.data()));
    if (env->ExceptionCheck()) return JNI_FALSE;
    if (ripple_image_median_argb_tile(source.data(),source.size(),width,start-top,rows,result.data(),result.size())!=1) return JNI_FALSE;
    env->SetIntArrayRegion(output,start*width,static_cast<jsize>(result.size()),reinterpret_cast<const jint *>(result.data()));
    return env->ExceptionCheck()?JNI_FALSE:JNI_TRUE;
  } catch (const std::bad_alloc &) {allocationFailure(env);return JNI_FALSE;}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_plasticbuild_ripple_RustImageNative_whiteRgb(JNIEnv *env,jobject,jintArray input,
    jint count,jbyteArray output,jint offset) {
  if (!input || !output || count<1 || count>kRgbPixels || offset<0) return JNI_FALSE;
  const jsize inputLength=env->GetArrayLength(input),outputLength=env->GetArrayLength(output);
  const int64_t bytes=static_cast<int64_t>(count)*3;
  if (env->ExceptionCheck() || inputLength<count || inputLength>kRgbPixels || outputLength>kPixels*3 ||
      static_cast<int64_t>(offset)+bytes>outputLength) return JNI_FALSE;
  try {
    std::vector<uint32_t> source(count);std::vector<uint8_t> result(static_cast<size_t>(bytes));
    env->GetIntArrayRegion(input,0,count,reinterpret_cast<jint *>(source.data()));
    if (env->ExceptionCheck()) return JNI_FALSE;
    if (ripple_image_white_rgb(source.data(),source.size(),result.data(),result.size())!=1) return JNI_FALSE;
    env->SetByteArrayRegion(output,offset,static_cast<jsize>(result.size()),reinterpret_cast<const jbyte *>(result.data()));
    return env->ExceptionCheck()?JNI_FALSE:JNI_TRUE;
  } catch (const std::bad_alloc &) {allocationFailure(env);return JNI_FALSE;}
}
