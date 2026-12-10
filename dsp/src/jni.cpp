// JNI bridge for org.openosc.core.dsp.NativeDsp (static methods).
#include <jni.h>

#include <algorithm>
#include <vector>

#include "openosc/dsp.hpp"

using namespace openosc::dsp;

namespace {
// Pins a primitive array for the duration of a call. No JNI calls may happen while one
// is held, so every function copies its outputs after the pins are released.
template <typename T, typename A>
struct Pin {
    JNIEnv *env;
    A array;
    T *ptr = nullptr;
    jsize len = 0;
    Pin(JNIEnv *e, A a) : env(e), array(a)
    {
        if (array) {
            len = env->GetArrayLength(array);
            ptr = static_cast<T *>(env->GetPrimitiveArrayCritical(array, nullptr));
        }
    }
    ~Pin()
    {
        if (ptr)
            env->ReleasePrimitiveArrayCritical(array, ptr, 0);
    }
    Pin(const Pin &) = delete;
    Pin &operator=(const Pin &) = delete;
};
using FPin = Pin<float, jfloatArray>;
using DPin = Pin<double, jdoubleArray>;

void writeEvents(JNIEnv *env, jdoubleArray out, const std::vector<DecodedEvent> &ev, int count)
{
    std::vector<double> flat(size_t(count) * 5);
    for (int i = 0; i < count; ++i) {
        flat[size_t(i) * 5 + 0] = ev[size_t(i)].tStart;
        flat[size_t(i) * 5 + 1] = ev[size_t(i)].tEnd;
        flat[size_t(i) * 5 + 2] = ev[size_t(i)].value;
        flat[size_t(i) * 5 + 3] = ev[size_t(i)].kind;
        flat[size_t(i) * 5 + 4] = ev[size_t(i)].flags;
    }
    if (count > 0)
        env->SetDoubleArrayRegion(out, 0, jsize(flat.size()), flat.data());
}

int eventCapacity(JNIEnv *env, jdoubleArray out, jint maxEvents)
{
    if (!out)
        return 0;
    return std::max(0, std::min<int>(maxEvents, env->GetArrayLength(out) / 5));
}
} // namespace

extern "C" {

JNIEXPORT jint JNICALL Java_org_openosc_core_dsp_NativeDsp_version(JNIEnv *, jclass)
{
    return 1;
}

JNIEXPORT jint JNICALL Java_org_openosc_core_dsp_NativeDsp_spectrum(JNIEnv *env, jclass, jfloatArray samples,
                                                                  jint n, jdouble dt, jint window,
                                                                  jfloatArray out, jdoubleArray info)
{
    SpectrumInfo si;
    {
        FPin s(env, samples), o(env, out);
        if (!s.ptr || !o.ptr)
            return 0;
        n = std::min<jint>(n, s.len);
        const int pow2 = floorPow2(std::max(1, int(n)));
        if (o.len < pow2 / 2 + 1)
            return 0;
        si = spectrumDbv(s.ptr, n, dt, Window(window), o.ptr);
    }
    if (info && env->GetArrayLength(info) >= 3) {
        const double v[3] = {si.binHz, si.peakHz, si.peakDbv};
        env->SetDoubleArrayRegion(info, 0, 3, v);
    }
    return si.bins;
}

JNIEXPORT void JNICALL Java_org_openosc_core_dsp_NativeDsp_resample(JNIEnv *env, jclass, jfloatArray src,
                                                                  jint srcCount, jdouble srcT0, jdouble srcDt,
                                                                  jdouble outT0, jdouble outDt, jfloatArray out,
                                                                  jint outCount, jboolean sinc)
{
    FPin s(env, src), o(env, out);
    if (!s.ptr || !o.ptr)
        return;
    srcCount = std::min<jint>(srcCount, s.len);
    outCount = std::min<jint>(outCount, o.len);
    if (sinc)
        sincResample(s.ptr, srcCount, srcT0, srcDt, outT0, outDt, o.ptr, outCount);
    else
        linearResample(s.ptr, srcCount, srcT0, srcDt, outT0, outDt, o.ptr, outCount);
}

JNIEXPORT void JNICALL Java_org_openosc_core_dsp_NativeDsp_measureAll(JNIEnv *env, jclass, jfloatArray v,
                                                                    jint n, jdouble dt, jdoubleArray out)
{
    double res[MeasCount];
    {
        FPin s(env, v);
        if (!s.ptr)
            return;
        measureAll(s.ptr, std::min<jint>(n, s.len), dt, res);
    }
    const jsize len = std::min<jsize>(env->GetArrayLength(out), MeasCount);
    env->SetDoubleArrayRegion(out, 0, len, res);
}

JNIEXPORT void JNICALL Java_org_openosc_core_dsp_NativeDsp_measureDelay(JNIEnv *env, jclass, jfloatArray a,
                                                                      jfloatArray b, jint n, jdouble dt,
                                                                      jdoubleArray out)
{
    double res[2];
    {
        FPin pa(env, a), pb(env, b);
        if (!pa.ptr || !pb.ptr)
            return;
        measureDelay(pa.ptr, pb.ptr, std::min({int(n), int(pa.len), int(pb.len)}), dt, res);
    }
    env->SetDoubleArrayRegion(out, 0, std::min<jsize>(2, env->GetArrayLength(out)), res);
}

JNIEXPORT void JNICALL Java_org_openosc_core_dsp_NativeDsp_math(JNIEnv *env, jclass, jfloatArray a,
                                                              jfloatArray b, jint n, jdouble dt, jint op,
                                                              jfloatArray out)
{
    FPin pa(env, a), pb(env, b), po(env, out);
    if (!pa.ptr || !po.ptr)
        return;
    int len = std::min<int>(n, std::min<int>(pa.len, po.len));
    if (pb.ptr)
        len = std::min<int>(len, pb.len);
    mathChannel(pa.ptr, pb.ptr, len, dt, MathOp(op), po.ptr);
}

JNIEXPORT void JNICALL Java_org_openosc_core_dsp_NativeDsp_average(JNIEnv *env, jclass, jfloatArray acc,
                                                                 jfloatArray x, jint n, jint count)
{
    FPin pa(env, acc), px(env, x);
    if (!pa.ptr || !px.ptr)
        return;
    averageInto(pa.ptr, px.ptr, std::min<int>(n, std::min<int>(pa.len, px.len)), count);
}

JNIEXPORT jint JNICALL Java_org_openosc_core_dsp_NativeDsp_decodeUart(
    JNIEnv *env, jclass, jfloatArray v, jint n, jdouble dt, jfloat threshold, jdouble baud, jint dataBits,
    jint parity, jdouble stopBits, jboolean invert, jboolean msbFirst, jdoubleArray out, jint maxEvents)
{
    const int cap = eventCapacity(env, out, maxEvents);
    std::vector<DecodedEvent> ev(size_t(std::max(1, cap)));
    int count = 0;
    {
        FPin s(env, v);
        if (!s.ptr || cap == 0)
            return 0;
        UartConfig cfg;
        cfg.baud = baud;
        cfg.dataBits = dataBits;
        cfg.parity = parity;
        cfg.stopBits = stopBits;
        cfg.invert = invert;
        cfg.msbFirst = msbFirst;
        count = decodeUart(s.ptr, std::min<jint>(n, s.len), dt, threshold, cfg, ev.data(), cap);
    }
    writeEvents(env, out, ev, count);
    return count;
}

JNIEXPORT jint JNICALL Java_org_openosc_core_dsp_NativeDsp_decodeI2c(JNIEnv *env, jclass, jfloatArray scl,
                                                                   jfloatArray sda, jint n, jdouble dt,
                                                                   jfloat thrScl, jfloat thrSda,
                                                                   jdoubleArray out, jint maxEvents)
{
    const int cap = eventCapacity(env, out, maxEvents);
    std::vector<DecodedEvent> ev(size_t(std::max(1, cap)));
    int count = 0;
    {
        FPin c(env, scl), d(env, sda);
        if (!c.ptr || !d.ptr || cap == 0)
            return 0;
        count = decodeI2c(c.ptr, d.ptr, std::min({int(n), int(c.len), int(d.len)}), dt, thrScl, thrSda,
                          ev.data(), cap);
    }
    writeEvents(env, out, ev, count);
    return count;
}

JNIEXPORT jint JNICALL Java_org_openosc_core_dsp_NativeDsp_decodeSpi(
    JNIEnv *env, jclass, jfloatArray sck, jfloatArray data, jint n, jdouble dt, jfloat thrSck, jfloat thrData,
    jint cpol, jint cpha, jint bits, jboolean msbFirst, jdouble frameGap, jdoubleArray out, jint maxEvents)
{
    const int cap = eventCapacity(env, out, maxEvents);
    std::vector<DecodedEvent> ev(size_t(std::max(1, cap)));
    int count = 0;
    {
        FPin c(env, sck), d(env, data);
        if (!c.ptr || !d.ptr || cap == 0)
            return 0;
        SpiConfig cfg;
        cfg.cpol = cpol;
        cfg.cpha = cpha;
        cfg.bits = bits;
        cfg.msbFirst = msbFirst;
        cfg.frameGap = frameGap;
        count = decodeSpi(c.ptr, d.ptr, std::min({int(n), int(c.len), int(d.len)}), dt, thrSck, thrData, cfg,
                          ev.data(), cap);
    }
    writeEvents(env, out, ev, count);
    return count;
}

} // extern "C"
