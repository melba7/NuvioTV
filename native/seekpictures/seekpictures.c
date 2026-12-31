/*
 * Makes the little pictures that are shown while the viewer looks for a place in a video.
 *
 * A key picture goes in as it is stored in the file, and a small one comes out as colours for a screen. It is decoded on
 * the processor, by the FFmpeg that the app ships for its second player, so that the decoders of the device are left to the
 * video that plays. That works for videos of any size, with 8 or 10 bits, and turns HDR into colours that look right on the
 * ordinary surface that the player's controls are drawn on.
 *
 * FFmpeg is looked up when it is needed instead of being linked. The app goes without pictures from here when it is missing
 * or when it is not the version whose headers this file was compiled with.
 */
#include <dlfcn.h>
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavutil/dovi_meta.h>
#include <libavutil/frame.h>
#include <libavutil/log.h>
#include <libavutil/mem.h>
#include <libavutil/pixdesc.h>

#ifndef AVCODEC_SO
#define AVCODEC_SO "libavcodec.so"
#define AVUTIL_SO "libavutil.so"
#endif

#define FUNCTIONS(X)                                                                                                       \
    X(codec, avcodec_version)                                                                                              \
    X(codec, avcodec_find_decoder_by_name)                                                                                 \
    X(codec, avcodec_alloc_context3)                                                                                       \
    X(codec, avcodec_open2)                                                                                                \
    X(codec, avcodec_send_packet)                                                                                          \
    X(codec, avcodec_receive_frame)                                                                                        \
    X(codec, avcodec_flush_buffers)                                                                                        \
    X(codec, avcodec_free_context)                                                                                         \
    X(codec, av_packet_alloc)                                                                                              \
    X(codec, av_new_packet)                                                                                                \
    X(codec, av_packet_unref)                                                                                              \
    X(codec, av_packet_free)                                                                                               \
    X(util, avutil_version)                                                                                                \
    X(util, av_frame_alloc)                                                                                                \
    X(util, av_frame_unref)                                                                                                \
    X(util, av_frame_free)                                                                                                 \
    X(util, av_frame_get_side_data)                                                                                        \
    X(util, av_pix_fmt_desc_get)                                                                                           \
    X(util, av_mallocz)                                                                                                    \
    X(util, av_log_set_level)

/* Each function is reached through a pointer that has its name and the type that the headers give it. */
static struct {
#define DECLARE(library, name) __typeof__(&name) name;
    FUNCTIONS(DECLARE)
#undef DECLARE
} ff;

static pthread_once_t looked_up = PTHREAD_ONCE_INIT;
static int is_ready = 0;

static float light_of_pq[4096];   /* From a value of PQ to how bright it is, with 1 for the white of an ordinary video. */
static float light_of_hlg[4096];  /* The same for HLG, before its own curve for a whole screen. */
static uint8_t shown_as[4096];    /* From light, with 1 for white, to what the screen is given. */

/* White paper in an HDR video has some 203 nits. */
#define WHITE_NITS 203.0

static void fill_tables(void) {
    for (int i = 0; i < 4096; i++) {
        double v = i / 4095.0;
        double p = pow(v, 1 / 78.84375);
        double top = p - 0.8359375;
        light_of_pq[i] = (float) (pow((top > 0 ? top : 0) / (18.8515625 - 18.6875 * p), 1 / 0.1593017578125) * 10000 / WHITE_NITS);
        light_of_hlg[i] = (float) (v <= 0.5 ? v * v / 3 : (exp((v - 0.55991073) / 0.17883277) + 0.28466892) / 12);
        shown_as[i] = (uint8_t) (pow(v, 1 / 2.2) * 255 + 0.5);
    }
}

static void look_up(void) {
    void *util = dlopen(AVUTIL_SO, RTLD_NOW);
    void *codec = dlopen(AVCODEC_SO, RTLD_NOW);
    if (!util || !codec) return;
#define LOOK_UP(library, name)                                                                                             \
    ff.name = (__typeof__(&name)) dlsym(library, #name);                                                                   \
    if (!ff.name) return;
    FUNCTIONS(LOOK_UP)
#undef LOOK_UP
    /* With another major version, what is read out of its structures here could be somewhere else in them. */
    if (ff.avcodec_version() >> 16 != LIBAVCODEC_VERSION_MAJOR || ff.avutil_version() >> 16 != LIBAVUTIL_VERSION_MAJOR) return;
    fill_tables();
    is_ready = 1;
}

typedef struct {
    AVCodecContext *context;
    AVPacket *packet;
    AVFrame *frame;
} Maker;

static void close_maker(Maker *maker) {
    if (!maker) return;
    if (maker->context) ff.avcodec_free_context(&maker->context);
    if (maker->packet) ff.av_packet_free(&maker->packet);
    if (maker->frame) ff.av_frame_free(&maker->frame);
    free(maker);
}

/*
 * The average of all points of a plane that each point of the small one stands for, in values from 0 to 1.
 * A plane can have its two colours side by side, so there are [step] values from one point to the next.
 */
static int shrink(const AVFrame *frame, const AVComponentDescriptor *part, int width, int height, int columns, int rows, float *out) {
    const uint8_t *data = frame->data[part->plane] + part->offset;
    const int line = frame->linesize[part->plane], step = part->step, shift = part->shift, is_wide = part->depth > 8;
    const float most = (float) ((1 << part->depth) - 1);
    int *edges = malloc((size_t) (columns + 1) * sizeof(int));
    uint32_t *sums = malloc((size_t) columns * sizeof(uint32_t));
    if (!edges || !sums) {
        free(edges);
        free(sums);
        return 0;
    }
    for (int x = 0; x <= columns; x++) edges[x] = (int) ((int64_t) x * width / columns);
    for (int y = 0; y < rows; y++) {
        int from = (int) ((int64_t) y * height / rows), until = (int) ((int64_t) (y + 1) * height / rows);
        if (until <= from) until = from + 1;
        memset(sums, 0, (size_t) columns * sizeof(uint32_t));
        for (int row = from; row < until; row++) {
            const uint8_t *points = data + (ptrdiff_t) row * line;
            for (int x = 0; x < columns; x++) {
                int end = edges[x + 1] > edges[x] ? edges[x + 1] : edges[x] + 1;
                uint32_t sum = 0;
                if (is_wide) {
                    for (int at = edges[x]; at < end; at++) sum += *(const uint16_t *) (points + (ptrdiff_t) at * step) >> shift;
                } else {
                    for (int at = edges[x]; at < end; at++) sum += points[(ptrdiff_t) at * step];
                }
                sums[x] += sum;
            }
        }
        for (int x = 0; x < columns; x++) {
            int wide = edges[x + 1] > edges[x] ? edges[x + 1] - edges[x] : 1;
            out[y * columns + x] = (float) sums[x] / ((float) (wide * (until - from)) * most);
        }
    }
    free(edges);
    free(sums);
    return 1;
}

static inline float between(float value, float least, float most) { return value < least ? least : value > most ? most : value; }

static inline float look_at(const float *table, float value) { return table[(int) (between(value, 0, 1) * 4095 + 0.5f)]; }

/* Light above that of white, which only HDR has, is squeezed into what an ordinary picture has left for it. */
static inline float squeeze(float light) {
    const float knee = 0.6f;
    return light <= knee ? light : knee + (1 - knee) * (1 - expf((knee - light) / (1 - knee)));
}

/* From the light of the wide colours of an HDR video to an ordinary picture. */
static uint32_t shown_light(float r, float g, float b) {
    float red = 1.6605f * r - 0.5876f * g - 0.0728f * b;
    float green = -0.1246f * r + 1.1329f * g - 0.0083f * b;
    float blue = -0.0182f * r - 0.1006f * g + 1.1187f * b;
    red = red > 0 ? red : 0;
    green = green > 0 ? green : 0;
    blue = blue > 0 ? blue : 0;
    float most = red > green ? red : green;
    if (blue > most) most = blue;
    if (most > 0.6f) {
        /* All three by the same factor keep their colour, while each by itself goes towards white. The eye expects some of both. */
        float same = squeeze(most) / most;
        red = 0.5f * (red * same + squeeze(red));
        green = 0.5f * (green * same + squeeze(green));
        blue = 0.5f * (blue * same + squeeze(blue));
    }
    uint32_t out = 0xFF;
    out = out << 8 | shown_as[(int) (between(red, 0, 1) * 4095 + 0.5f)];
    out = out << 8 | shown_as[(int) (between(green, 0, 1) * 4095 + 0.5f)];
    return out << 8 | shown_as[(int) (between(blue, 0, 1) * 4095 + 0.5f)];
}

typedef struct {
    float red_share, blue_share;                   /* How much of the brightness is red and blue. */
    float black, range, colour_range;              /* Where brightness begins, and how much of the values are used. */
} Colours;

static Colours colours_of(const AVFrame *frame, int depth) {
    Colours c;
    int space = frame->colorspace;
    if (space == AVCOL_SPC_UNSPECIFIED || space == AVCOL_SPC_RESERVED) {
        /* Small videos have the colours of old televisions, all others those of new ones. */
        space = frame->color_trc == AVCOL_TRC_SMPTE2084 || frame->color_trc == AVCOL_TRC_ARIB_STD_B67 ? AVCOL_SPC_BT2020_NCL
            : frame->height < 600 && frame->width < 1200 ? AVCOL_SPC_SMPTE170M : AVCOL_SPC_BT709;
    }
    switch (space) {
        case AVCOL_SPC_BT2020_NCL: case AVCOL_SPC_BT2020_CL: c.red_share = 0.2627f; c.blue_share = 0.0593f; break;
        case AVCOL_SPC_SMPTE170M: case AVCOL_SPC_BT470BG: case AVCOL_SPC_FCC: c.red_share = 0.299f; c.blue_share = 0.114f; break;
        case AVCOL_SPC_SMPTE240M: c.red_share = 0.212f; c.blue_share = 0.087f; break;
        default: c.red_share = 0.2126f; c.blue_share = 0.0722f;
    }
    /* The values of the narrow range are those of 8 bits with more digits. */
    float most = (float) ((1 << depth) - 1), unit = (float) (1 << (depth - 8)) / most;
    int is_full = frame->color_range == AVCOL_RANGE_JPEG;
    c.black = is_full ? 0 : 16 * unit;
    c.range = is_full ? 1 : 219 * unit;
    c.colour_range = is_full ? 1 : 224 * unit;
    return c;
}

static float number(AVRational r) { return r.den ? (float) r.num / (float) r.den : 0; }

/* The colours of Dolby Vision without a picture underneath that others can show (profile 5): the way to them is stored with it. */
static const AVDOVIColorMetadata *own_colours(const AVFrame *frame) {
    if (frame->color_trc == AVCOL_TRC_SMPTE2084 || frame->color_trc == AVCOL_TRC_ARIB_STD_B67 || frame->color_trc == AVCOL_TRC_BT709) return NULL;
    const AVFrameSideData *data = ff.av_frame_get_side_data(frame, AV_FRAME_DATA_DOVI_METADATA);
    return data ? av_dovi_get_color((const AVDOVIMetadata *) data->data) : NULL;
}

/* Turns brightness and the two parts of colour, each from 0 to 1, into what a screen is given. */
static void colour(const AVFrame *frame, int depth, const float *y, const float *u, const float *v, int count, uint32_t *out) {
    const AVDOVIColorMetadata *own = own_colours(frame);
    if (own) {
        float to_rgb[9], offset[3], to_light[9];
        for (int i = 0; i < 9; i++) {
            to_rgb[i] = number(own->ycc_to_rgb_matrix[i]);
            to_light[i] = number(own->rgb_to_lms_matrix[i]);
        }
        for (int i = 0; i < 3; i++) offset[i] = number(own->ycc_to_rgb_offset[i]);
        for (int i = 0; i < count; i++) {
            float a = y[i] - offset[0], b = u[i] - offset[1], c = v[i] - offset[2];
            float e = look_at(light_of_pq, to_rgb[0] * a + to_rgb[1] * b + to_rgb[2] * c);
            float f = look_at(light_of_pq, to_rgb[3] * a + to_rgb[4] * b + to_rgb[5] * c);
            float g = look_at(light_of_pq, to_rgb[6] * a + to_rgb[7] * b + to_rgb[8] * c);
            float l = to_light[0] * e + to_light[1] * f + to_light[2] * g;
            float m = to_light[3] * e + to_light[4] * f + to_light[5] * g;
            float s = to_light[6] * e + to_light[7] * f + to_light[8] * g;
            out[i] = shown_light(3.06441879f * l - 2.16597676f * m + 0.10155818f * s, -0.65612108f * l + 1.78554118f * m - 0.12943749f * s,
                                 0.01736321f * l - 0.04725154f * m + 1.03004253f * s);
        }
        return;
    }
    const Colours c = colours_of(frame, depth);
    const float green_share = 1 - c.red_share - c.blue_share;
    const float to_red = 2 * (1 - c.red_share), to_blue = 2 * (1 - c.blue_share);
    const float middle = (float) (1 << (depth - 1)) / (float) ((1 << depth) - 1);
    const int is_pq = frame->color_trc == AVCOL_TRC_SMPTE2084, is_hlg = frame->color_trc == AVCOL_TRC_ARIB_STD_B67;
    for (int i = 0; i < count; i++) {
        float bright = (y[i] - c.black) / c.range, blue = (u[i] - middle) / c.colour_range, red = (v[i] - middle) / c.colour_range;
        float r = bright + to_red * red, b = bright + to_blue * blue;
        float g = (bright - c.red_share * r - c.blue_share * b) / green_share;
        if (is_pq) {
            out[i] = shown_light(look_at(light_of_pq, r), look_at(light_of_pq, g), look_at(light_of_pq, b));
        } else if (is_hlg) {
            r = look_at(light_of_hlg, r);
            g = look_at(light_of_hlg, g);
            b = look_at(light_of_hlg, b);
            /* As on a screen of 1000 nits. */
            float screen = powf(0.2627f * r + 0.678f * g + 0.0593f * b + 1e-6f, 0.2f) * (float) (1000 / WHITE_NITS);
            out[i] = shown_light(r * screen, g * screen, b * screen);
        } else {
            out[i] = 0xFF000000u | (uint32_t) (between(r, 0, 1) * 255 + 0.5f) << 16 | (uint32_t) (between(g, 0, 1) * 255 + 0.5f) << 8
                | (uint32_t) (between(b, 0, 1) * 255 + 0.5f);
        }
    }
}

/* The small picture with its width and height in front, or null when it cannot be made. */
static jintArray small_picture(JNIEnv *env, const AVFrame *frame, int most_wide, int most_high) {
    const AVPixFmtDescriptor *format = ff.av_pix_fmt_desc_get(frame->format);
    const uint64_t others = AV_PIX_FMT_FLAG_BE | AV_PIX_FMT_FLAG_PAL | AV_PIX_FMT_FLAG_BITSTREAM | AV_PIX_FMT_FLAG_HWACCEL
        | AV_PIX_FMT_FLAG_RGB | AV_PIX_FMT_FLAG_FLOAT;
    if (!format || format->flags & others || frame->width < 16 || frame->height < 16) return NULL;
    /* Points that are wider than high are common on old discs. */
    double wide = frame->width, high = frame->height;
    AVRational point = frame->sample_aspect_ratio;
    if (point.num > 0 && point.den > 0 && point.num < point.den * 4 && point.den < point.num * 4) wide = wide * point.num / point.den;
    double scale = most_wide / wide < most_high / high ? most_wide / wide : most_high / high;
    if (scale > 1) scale = 1;
    int columns = (int) (wide * scale + 0.5) & ~1, rows = (int) (high * scale + 0.5) & ~1;
    if (columns < 2 || rows < 2) return NULL;

    const size_t count = (size_t) columns * (size_t) rows;
    float *values = malloc(3 * count * sizeof(float));
    jint *out = malloc((count + 2) * sizeof(jint));
    jintArray result = NULL;
    if (values && out) {
        float *y = values, *u = values + count, *v = values + 2 * count;
        int is_made = shrink(frame, &format->comp[0], frame->width, frame->height, columns, rows, y);
        if (format->nb_components >= 3) {
            int half_wide = AV_CEIL_RSHIFT(frame->width, format->log2_chroma_w), half_high = AV_CEIL_RSHIFT(frame->height, format->log2_chroma_h);
            is_made = is_made && shrink(frame, &format->comp[1], half_wide, half_high, columns, rows, u)
                && shrink(frame, &format->comp[2], half_wide, half_high, columns, rows, v);
        } else {
            for (size_t i = 0; i < count; i++) u[i] = v[i] = (float) (1 << (format->comp[0].depth - 1)) / (float) ((1 << format->comp[0].depth) - 1);
        }
        if (is_made) {
            colour(frame, format->comp[0].depth, y, u, v, (int) count, (uint32_t *) out + 2);
            out[0] = columns;
            out[1] = rows;
            result = (*env)->NewIntArray(env, (jsize) count + 2);
            if (result) (*env)->SetIntArrayRegion(env, result, 0, (jsize) count + 2, out);
        }
    }
    free(values);
    free(out);
    return result;
}

/* A decoder by its name, with what the file says about all of its pictures, on so many [threads]. 0 when there is none. */
JNIEXPORT jlong JNICALL Java_com_nuvio_tv_core_seek_NativePictures_open(JNIEnv *env, jobject self, jstring name, jbyteArray set_up, jint width, jint height, jint threads) {
    (void) self;
    pthread_once(&looked_up, look_up);
    if (!is_ready) return 0;
    const char *text = (*env)->GetStringUTFChars(env, name, NULL);
    if (!text) return 0;
    const AVCodec *decoder = ff.avcodec_find_decoder_by_name(text);
    (*env)->ReleaseStringUTFChars(env, name, text);
    Maker *maker = decoder ? calloc(1, sizeof(Maker)) : NULL;
    if (!maker) return 0;
    ff.av_log_set_level(AV_LOG_QUIET);
    maker->context = ff.avcodec_alloc_context3(decoder);
    maker->packet = ff.av_packet_alloc();
    maker->frame = ff.av_frame_alloc();
    if (!maker->context || !maker->packet || !maker->frame) {
        close_maker(maker);
        return 0;
    }
    AVCodecContext *context = maker->context;
    context->width = width;
    context->height = height;
    /* They share the one picture. With a picture for each of them, all would have to wait for the ones that come after. */
    context->thread_count = threads;
    context->thread_type = FF_THREAD_SLICE;
    /* A picture that others lean on is shown even if one it leans on itself is missing. */
    context->flags |= AV_CODEC_FLAG_LOW_DELAY | AV_CODEC_FLAG_OUTPUT_CORRUPT;
    context->flags2 |= AV_CODEC_FLAG2_FAST | AV_CODEC_FLAG2_SHOW_ALL;
    /* The edges of the blocks do not show in a small picture, and smoothing them takes a good part of the time. */
    context->skip_loop_filter = AVDISCARD_ALL;
    jsize length = set_up ? (*env)->GetArrayLength(env, set_up) : 0;
    if (length > 0) {
        context->extradata = ff.av_mallocz((size_t) length + AV_INPUT_BUFFER_PADDING_SIZE);
        if (context->extradata) {
            (*env)->GetByteArrayRegion(env, set_up, 0, length, (jbyte *) context->extradata);
            context->extradata_size = length;
        }
    }
    if (ff.avcodec_open2(context, decoder, NULL) < 0) {
        close_maker(maker);
        return 0;
    }
    return (jlong) (intptr_t) maker;
}

/* The small picture of the key picture in the first [length] bytes of [stored], with its width and height in front. */
JNIEXPORT jintArray JNICALL Java_com_nuvio_tv_core_seek_NativePictures_make(JNIEnv *env, jobject self, jlong handle, jbyteArray stored, jint length, jint most_wide, jint most_high) {
    (void) self;
    Maker *maker = (Maker *) (intptr_t) handle;
    if (!maker || length <= 0 || length > (*env)->GetArrayLength(env, stored)) return NULL;
    if (ff.av_new_packet(maker->packet, length) < 0) return NULL;
    (*env)->GetByteArrayRegion(env, stored, 0, length, (jbyte *) maker->packet->data);
    maker->packet->flags |= AV_PKT_FLAG_KEY;
    jintArray made = NULL;
    if (ff.avcodec_send_packet(maker->context, maker->packet) >= 0) {
        /* Nothing follows it, so that the decoder hands it out at once. */
        ff.avcodec_send_packet(maker->context, NULL);
        while (ff.avcodec_receive_frame(maker->context, maker->frame) >= 0) {
            if (!made && !(*env)->ExceptionCheck(env)) made = small_picture(env, maker->frame, most_wide, most_high);
            ff.av_frame_unref(maker->frame);
        }
    }
    ff.av_packet_unref(maker->packet);
    ff.avcodec_flush_buffers(maker->context);
    return made;
}

JNIEXPORT void JNICALL Java_com_nuvio_tv_core_seek_NativePictures_close(JNIEnv *env, jobject self, jlong handle) {
    (void) env;
    (void) self;
    close_maker((Maker *) (intptr_t) handle);
}
