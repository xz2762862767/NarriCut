package com.antigem.filmtalk;

import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.List;

/**
 * 成片渲染器（纯系统能力，无 ffmpeg）：
 * MediaCodec 硬件解码 → OpenGL ES 渲染（模糊背景 + 居中画面 + 花字字幕 + 标题卡 + 进度条）→ MediaCodec 硬件编码 H.264。
 */
public final class VideoComposer {
    private VideoComposer() {}

    public static final int FPS = 30;
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    public interface Progress {
        void onProgress(int percent, String message);
    }

    public interface CancelCheck {
        void check() throws Exception;
    }

    public static class Options {
        public File source;
        public File outVideo;
        public int outW;
        public int outH;
        public boolean vertical;
        public long totalMs;
        public String title;
        public List<AudioMixer.Cue> cues;
        public float captionCenterFrac; // >0 表示已检测到原片对话字幕的纵向中心比例（0..1），解说字幕压到同一位置
        public float captionBandHeightFrac; // 原片对话字幕文字带在源画面里的高度比例
    }

    // ------------------------------------------------------------ GL 工具

    private static final class Quad {
        float[] pos = new float[8];
        float[] uv = new float[8];
    }

    private static class Program {
        int id;
        int aPos;
        int aTex;
        int uST;
        int uStepX;
        int uStepY;
        int uAlpha;
        int uColor;
        int sTex;
    }

    private static int compileShader(int type, String src) throws IOException {
        int sh = GLES20.glCreateShader(type);
        GLES20.glShaderSource(sh, src);
        GLES20.glCompileShader(sh);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(sh);
            GLES20.glDeleteShader(sh);
            throw new IOException("着色器编译失败：" + log);
        }
        return sh;
    }

    private static Program linkProgram(String vs, String fs) throws IOException {
        int v = compileShader(GLES20.GL_VERTEX_SHADER, vs);
        int f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs);
        int id = GLES20.glCreateProgram();
        GLES20.glAttachShader(id, v);
        GLES20.glAttachShader(id, f);
        GLES20.glBindAttribLocation(id, 0, "aPos");
        GLES20.glBindAttribLocation(id, 1, "aTex");
        GLES20.glLinkProgram(id);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, ok, 0);
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        if (ok[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(id);
            GLES20.glDeleteProgram(id);
            throw new IOException("着色器链接失败：" + log);
        }
        Program p = new Program();
        p.id = id;
        p.aPos = GLES20.glGetAttribLocation(id, "aPos");
        p.aTex = GLES20.glGetAttribLocation(id, "aTex");
        p.uST = GLES20.glGetUniformLocation(id, "uST");
        p.uStepX = GLES20.glGetUniformLocation(id, "uStepX");
        p.uStepY = GLES20.glGetUniformLocation(id, "uStepY");
        p.uAlpha = GLES20.glGetUniformLocation(id, "uAlpha");
        p.uColor = GLES20.glGetUniformLocation(id, "uColor");
        p.sTex = GLES20.glGetUniformLocation(id, "sTex");
        return p;
    }

    private static final String VS_SIMPLE =
            "attribute vec2 aPos; attribute vec2 aTex; varying vec2 vTex;" +
            "void main(){ vTex = aTex; gl_Position = vec4(aPos, 0.0, 1.0); }";

    private static final String FS_EXTERNAL =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;" +
            "uniform samplerExternalOES sTex; uniform mat4 uST; varying vec2 vTex;" +
            "void main(){ gl_FragColor = texture2D(sTex, (uST * vec4(vTex, 0.0, 1.0)).xy); }";

    private static final String FS_BLUR =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;" +
            "uniform samplerExternalOES sTex; uniform mat4 uST; uniform vec2 uStepX; uniform vec2 uStepY; varying vec2 vTex;" +
            "void main(){" +
            "  vec2 uv = (uST * vec4(vTex, 0.0, 1.0)).xy;" +
            "  vec3 c = texture2D(sTex, uv).rgb * 0.16;" +
            "  c += (texture2D(sTex, uv + uStepX).rgb + texture2D(sTex, uv - uStepX).rgb) * 0.12;" +
            "  c += (texture2D(sTex, uv + uStepX * 2.2).rgb + texture2D(sTex, uv - uStepX * 2.2).rgb) * 0.07;" +
            "  c += (texture2D(sTex, uv + uStepY).rgb + texture2D(sTex, uv - uStepY).rgb) * 0.11;" +
            "  c += (texture2D(sTex, uv + uStepY * 2.2).rgb + texture2D(sTex, uv - uStepY * 2.2).rgb) * 0.06;" +
            "  gl_FragColor = vec4(c * 0.74, 1.0);" +
            "}";

    private static final String FS_BITMAP =
            "precision mediump float;" +
            "uniform sampler2D sTex; uniform float uAlpha; varying vec2 vTex;" +
            "void main(){ vec4 c = texture2D(sTex, vTex); gl_FragColor = vec4(c.rgb * uAlpha, c.a * uAlpha); }";

    private static final String VS_SOLID =
            "attribute vec2 aPos; void main(){ gl_Position = vec4(aPos, 0.0, 1.0); }";

    private static final String FS_SOLID =
            "precision mediump float; uniform vec4 uColor; void main(){ gl_FragColor = uColor; }";

    private static final int[] SX = {-1, 1, -1, 1};
    private static final int[] SY = {1, 1, -1, -1};

    /** 计算外部纹理四边形角点（TL,TR,BL,BR）：cover/contain、居中偏移、旋转元数据都体现在 NDC 坐标里。 */
    static Quad makeExternalQuad(int outW, int outH, int rawW, int rawH, int rotation, boolean cover, float cy) {
        Quad q = new Quad();
        int rotW = (rotation % 180 == 0) ? rawW : rawH;
        int rotH = (rotation % 180 == 0) ? rawH : rawW;
        float aspect = rotW / (float) Math.max(1, rotH);
        float outAspect = outW / (float) outH;
        float wPx, hPx;
        if (cover) {
            if (aspect > outAspect) { hPx = outH; wPx = outH * aspect; }
            else { wPx = outW; hPx = outW / aspect; }
        } else {
            if (aspect > outAspect) { wPx = outW; hPx = outW / aspect; }
            else { hPx = outH; wPx = outH * aspect; }
        }
        float ex = wPx / outW; // NDC 半宽（1=铺满）
        float ey = hPx / outH;
        float baseX, baseY;
        if (rotation % 180 == 0) { baseX = ex; baseY = ey; }
        else { baseX = ey; baseY = ex; }
        double ang = Math.toRadians(-rotation); // NDC 逆时针为正，画面顺时针旋转用负角
        float cos = (float) Math.cos(ang);
        float sin = (float) Math.sin(ang);
        for (int i = 0; i < 4; i++) {
            float lx = SX[i] * baseX;
            float ly = SY[i] * baseY;
            q.pos[i * 2] = lx * cos - ly * sin;
            q.pos[i * 2 + 1] = cy + lx * sin + ly * cos;
            q.uv[i * 2] = SX[i] * 0.5f + 0.5f;
            q.uv[i * 2 + 1] = SY[i] * 0.5f + 0.5f;
        }
        return q;
    }

    private static Quad fullBitmapQuad() {
        Quad q = new Quad();
        float[] uvs = {0, 0, 1, 0, 0, 1, 1, 1};
        for (int i = 0; i < 4; i++) {
            q.pos[i * 2] = SX[i];
            q.pos[i * 2 + 1] = SY[i];
            q.uv[i * 2] = uvs[i * 2];
            q.uv[i * 2 + 1] = uvs[i * 2 + 1];
        }
        return q;
    }

    private static Quad rectQuad(float x0, float y0, float x1, float y1) {
        Quad q = new Quad();
        float[] xs = {x0, x1, x0, x1};
        float[] ys = {y1, y1, y0, y0};
        for (int i = 0; i < 4; i++) {
            q.pos[i * 2] = xs[i];
            q.pos[i * 2 + 1] = ys[i];
        }
        return q;
    }

    private static FloatBuffer fb(float[] arr) {
        FloatBuffer b = ByteBuffer.allocateDirect(arr.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(arr).position(0);
        return b;
    }

    private static void drawExternal(Program p, Quad q, float[] stMatrix, int texId, float dx, float dy) {
        GLES20.glUseProgram(p.id);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(p.sTex, 0);
        if (p.uST >= 0) GLES20.glUniformMatrix4fv(p.uST, 1, false, stMatrix, 0);
        if (p.uStepX >= 0) GLES20.glUniform2f(p.uStepX, dx, 0f);
        if (p.uStepY >= 0) GLES20.glUniform2f(p.uStepY, 0f, dy);
        bindQuad(p, q);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(p.aPos);
        if (p.aTex >= 0) GLES20.glDisableVertexAttribArray(p.aTex);
    }

    private static void drawBitmap(Program p, Quad q, int texId, float alpha) {
        GLES20.glUseProgram(p.id);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(p.sTex, 0);
        GLES20.glUniform1f(p.uAlpha, alpha);
        bindQuad(p, q);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(p.aPos);
        if (p.aTex >= 0) GLES20.glDisableVertexAttribArray(p.aTex);
    }

    private static void drawSolid(Program p, Quad q, float r, float g, float b, float a) {
        GLES20.glUseProgram(p.id);
        // 预乘 alpha
        GLES20.glUniform4f(p.uColor, r * a, g * a, b * a, a);
        GLES20.glEnableVertexAttribArray(p.aPos);
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 0, fb(q.pos));
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(p.aPos);
    }

    private static void bindQuad(Program p, Quad q) {
        GLES20.glEnableVertexAttribArray(p.aPos);
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 0, fb(q.pos));
        if (p.aTex >= 0) {
            GLES20.glEnableVertexAttribArray(p.aTex);
            GLES20.glVertexAttribPointer(p.aTex, 2, GLES20.GL_FLOAT, false, 0, fb(q.uv));
        }
    }

    // ------------------------------------------------------------ 字幕 / 标题卡绘制

    private static final class Overlay {
        final int W, H;
        final boolean vertical;
        final float u;
        final List<AudioMixer.Cue> cues;
        final float captionCenterFrac;
        final float captionBandHeightFrac;
        Bitmap overlayBmp, titleBmp;
        Canvas overlayCanvas, titleCanvas;
        int overlayTex = -1, titleTex = -1;
        int currentCue = -2;
        TextPaint subFill, subStroke;
        int maxSubW;

        Overlay(int W, int H, boolean vertical, List<AudioMixer.Cue> cues, String title,
                float captionCenterFrac, float captionBandHeightFrac) {
            this.W = W;
            this.H = H;
            this.vertical = vertical;
            this.u = Math.min(W, H) / 1080f;
            this.cues = cues;
            this.captionCenterFrac = captionCenterFrac;
            this.captionBandHeightFrac = captionBandHeightFrac;
            overlayBmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            titleBmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            overlayCanvas = new Canvas(overlayBmp);
            titleCanvas = new Canvas(titleBmp);
            maxSubW = (int) (W * (vertical ? 0.86f : 0.84f));
            float subSize = (vertical ? 54f : 42f) * u;
            // 解说字幕：抖音参考同款大号粗体白字 + 黑色描边/落影 + 透明白光柔光背景，无标点，干净醒目
            Typeface boldSans;
            try {
                boldSans = Typeface.create("sans-serif", Typeface.BOLD);
            } catch (Throwable t) {
                boldSans = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD);
            }
            subFill = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
            subFill.setTypeface(boldSans);
            subFill.setTextSize(subSize);
            subFill.setColor(0xFFFFFFFF);
            subFill.setTextAlign(Paint.Align.CENTER);
            try { subFill.setLetterSpacing(0.015f); } catch (Throwable ignored) {}
            subFill.setShadowLayer(8f * u, 0f, 2.5f * u, 0xCC000000);
            subStroke = new TextPaint(subFill);
            subStroke.setStyle(Paint.Style.STROKE);
            subStroke.setStrokeWidth(6f * u);
            subStroke.setStrokeJoin(Paint.Join.ROUND);
            subStroke.setStrokeCap(Paint.Cap.ROUND);
            subStroke.setColor(0xFF101010);
            subStroke.clearShadowLayer();
            int[] t = new int[2];
            GLES20.glGenTextures(1, t, 0);
            overlayTex = t[0];
            setup2DTexture(overlayTex);
            GLES20.glGenTextures(1, t, 0);
            titleTex = t[0];
            setup2DTexture(titleTex);
            // 画面不再显示标题卡 / 水印，标题只用于 App 作品库展示
            updateCue(-1);
        }

        private static void setup2DTexture(int tex) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        private void upload(int tex, Bitmap bmp) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        }

        private void drawBase(Canvas c) {
            overlayBmp.eraseColor(0);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            // 只保留底部轻微压暗来托住字幕；顶部不再压暗，也不绘制任何水印或标题卡，画面保持干净
            p.setShader(new LinearGradient(0, H * 0.62f, 0, H,
                    new int[]{0x00000000, 0x40000000, 0x99000000},
                    new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP));
            c.drawRect(0, H * 0.62f, W, H, p);
        }

        private StaticLayout buildLayout(String text, TextPaint paint) {
            return StaticLayout.Builder.obtain(text, 0, text.length(), paint, maxSubW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setLineSpacing(6f * u, 1.03f)
                    .setIncludePad(false)
                    .build();
        }

        /** 透明径向渐变阴影：中心较深可遮住原片字幕，四周羽化透明，不出现黑色矩形块。 */
        private void drawShadowBlob(float centerX, float centerY, float rx, float ry) {
            try {
                overlayCanvas.save();
                overlayCanvas.scale(1f, ry / rx, centerX, centerY);
                Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
                shadow.setShader(new RadialGradient(centerX, centerY, rx,
                        new int[]{0xE8000000, 0xDC000000, 0x90000000, 0x00000000},
                        new float[]{0.0f, 0.66f, 0.84f, 1.0f}, Shader.TileMode.CLAMP));
                overlayCanvas.drawCircle(centerX, centerY, rx, shadow);
                overlayCanvas.restore();
            } catch (Throwable ignored) {
                Paint dark = new Paint(Paint.ANTI_ALIAS_FLAG);
                dark.setColor(0x99000000);
                overlayCanvas.drawOval(new RectF(centerX - rx, centerY - ry, centerX + rx, centerY + ry), dark);
            }
        }

        void updateCue(int idx) {
            if (idx == currentCue) return;
            currentCue = idx;
            drawBase(overlayCanvas);
            boolean drewText = false;
            if (idx >= 0 && idx < cues.size()) {
                String text = cues.get(idx).text;
                if (text != null && !text.isEmpty()) {
                    // 去掉逗号、句号、问号、感叹号、引号、破折号等所有标点，只留文字，画面更干净
                    String line = text.replace("\n", " ").replace("\r", " ").trim();
                    line = line.replaceAll("[，。、；：！？,.;:!?…—–\\-·~～\\\"'“”‘’《》〈〉（）()【】\\[\\]「」『』]", "");
                    line = line.replaceAll("\\s+", " ").trim();
                    if (!line.isEmpty()) {
                        float centerX = W / 2f;
                        // 所有画幅统一按画面宽度 4.5% 作为解说字号（1080 宽竖屏 = 49px），跟原片大小/9:16/16:9 视觉大小一致
                        float baseSize = W * 0.045f;
                        float k = baseSize / 54f; // 其余描边/阴影/柔光也按字号等比缩放
                        float safeW = W - 72f * k;
                        subFill.setTextAlign(Paint.Align.CENTER);
                        subStroke.setTextAlign(Paint.Align.CENTER);
                        subFill.setTextSize(baseSize);
                        subStroke.setTextSize(baseSize);
                        subStroke.setStrokeWidth(6f * k);
                        subFill.setShadowLayer(8f * k, 0f, 2.5f * k, 0xCC000000);
                        float textW = subFill.measureText(line);
                        if (textW > safeW) {
                            float ns = baseSize * safeW / textW;
                            float nk = ns / 54f;
                            subFill.setTextSize(ns);
                            subStroke.setTextSize(ns);
                            subStroke.setStrokeWidth(6f * nk);
                            subFill.setShadowLayer(8f * nk, 0f, 2.5f * nk, 0xCC000000);
                            k = nk;
                            textW = subFill.measureText(line);
                        }
                        Paint.FontMetrics fm = subFill.getFontMetrics();
                        // 精准对齐原片对话字幕：检测到原文字幕位置时，让解说文案中心正好压在原文字幕中心上
                        // captionCenterFrac 已由合成器换算成成片画布内的纵向比例（竖屏+横屏片源时可能落在 0.3~0.6 的中间横带里）
                        float centerFrac = (captionCenterFrac > 0.03f && captionCenterFrac < 0.985f) ? captionCenterFrac : 0.91f;
                        float centerY = H * centerFrac;
                        float baseline = centerY - (fm.ascent + fm.descent) / 2f;
                        float topLimit = 18f * k - fm.ascent;
                        float bottomLimit = H - 16f * k - fm.descent;
                        if (baseline > bottomLimit) baseline = bottomLimit;
                        if (baseline < topLimit) baseline = topLimit;
                        // 透明渐变阴影：不用黑色矩形硬底，改用大范围径向渐变的半透明暗影（中心较深可盖住原片文字，四周自然羽化消失）
                        float gx = 30f * k, gy = 14f * k;
                        float left = centerX - textW / 2f - gx;
                        float right = centerX + textW / 2f + gx;
                        float top = baseline + fm.ascent - gy;
                        float bottom = baseline + fm.descent + gy;
                        float rx = Math.max(textW / 2f + 85f * k, W * 0.46f);
                        float srcBandHalf = H * Math.max(0f, captionBandHeightFrac) * 0.5f;
                        float ry = Math.max((fm.descent - fm.ascent) / 2f + 42f * k, srcBandHalf + 42f * k);
                        ry = Math.max(ry, H * 0.036f);
                        rx = Math.max(rx, ry * 1.7f);
                        drewText = true;
                        drawShadowBlob(centerX, centerY, rx, ry);
                        try {
                            // 文字周围透明白光柔光，让阴影过渡更柔和，不像黑块
                            Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
                            glow.setColor(0x30FFFFFF);
                            glow.setMaskFilter(new BlurMaskFilter(18f * k, BlurMaskFilter.Blur.NORMAL));
                            overlayCanvas.drawRoundRect(new RectF(left, top, right, bottom), 24f * u, 24f * u, glow);
                        } catch (Throwable ignored) {}
                        overlayCanvas.drawText(line, centerX, baseline, subStroke);
                        overlayCanvas.drawText(line, centerX, baseline, subFill);
                    }
                }
            }
            upload(overlayTex, overlayBmp);
        }

        private void buildTitle(String title) {
            titleBmp.eraseColor(0);
            Canvas c = titleCanvas;
            if (title == null || title.isEmpty()) {
                upload(titleTex, titleBmp);
                return;
            }
            float marginX = W * 0.055f;
            float top = H * (vertical ? 0.058f : 0.065f);
            float boxW = W - 2f * marginX;
            float padL = 58f * u, padR = 46f * u, padT = 32f * u, padB = 34f * u;
            float tagSize = 31f * u;
            float titleSize = (vertical ? 62f : 58f) * u;
            float textW = boxW - padL - padR;

            TextPaint tag = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            tag.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
            tag.setTextSize(tagSize);
            tag.setColor(0xFFFFC24B);
            tag.setLetterSpacing(0.06f);

            TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            tp.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
            tp.setTextSize(titleSize);
            tp.setColor(0xFFFFFFFF);
            tp.setShadowLayer(5f * u, 0, 2f * u, 0xAA000000);

            StaticLayout tl = StaticLayout.Builder.obtain(title, 0, title.length(), tp, (int) textW)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setLineSpacing(4f * u, 1.02f)
                    .setIncludePad(false)
                    .build();

            float tagH = tagSize * 1.3f;
            float boxH = padT + tagH + 12f * u + tl.getHeight() + padB;
            RectF box = new RectF(marginX, top, marginX + boxW, top + boxH);

            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor(0xF2101017);
            c.drawRoundRect(box, 28f * u, 28f * u, bg);
            Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(2f * u);
            border.setColor(0x55FFC24B);
            c.drawRoundRect(box, 28f * u, 28f * u, border);

            Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
            bar.setColor(0xFFFFB648);
            c.drawRoundRect(new RectF(marginX + 22f * u, top + padT * 0.75f,
                    marginX + 34f * u, top + boxH - padB * 0.75f), 6f * u, 6f * u, bar);

            float tx = marginX + padL;
            c.drawText("本地影视解说 · 离线成片", tx, top + padT + tagSize, tag);
            c.save();
            c.translate(tx, top + padT + tagH + 12f * u);
            tl.draw(c);
            c.restore();
            upload(titleTex, titleBmp);
        }

        int cueAt(long tMs) {
            int lo = 0, hi = cues.size() - 1, ans = -1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                AudioMixer.Cue c = cues.get(mid);
                if (tMs < c.startMs) hi = mid - 1;
                else if (tMs >= c.endMs) lo = mid + 1;
                else { ans = mid; break; }
            }
            return ans;
        }
    }

    // ------------------------------------------------------------ 主流程

    public static void compose(Options o, Progress cb, CancelCheck cancel) throws Exception {
        if (o == null || o.source == null || !o.source.exists()) throw new IOException("源视频不存在");
        if (o.outVideo == null) throw new IOException("输出路径为空");
        if (o.outVideo.exists()) o.outVideo.delete();
        final int W = o.outW, H = o.outH;
        final long totalUs = Math.max(1000L, o.totalMs) * 1000L;

        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        MediaCodec enc = null;
        MediaMuxer muxer = null;
        Surface decoderSurface = null;
        SurfaceTexture st = null;
        Surface inputSurface = null;
        EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
        EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
        EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
        Overlay overlay = null;
        Program progExternal = null, progBitmap = null, progSolid = null;
        int extTex = -1;
        int bgTex = -1;
        Bitmap bgBmp = null;
        final TrackState ts = new TrackState();
        boolean success = false;
        try {
            ex.setDataSource(o.source.getAbsolutePath());
            int vTrack = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) { vTrack = i; fmt = f; break; }
            }
            if (vTrack < 0 || fmt == null) throw new IOException("源文件里没有画面轨道");
            ex.selectTrack(vTrack);
            String vMime = fmt.getString(MediaFormat.KEY_MIME);
            int codedW = fmt.getInteger(MediaFormat.KEY_WIDTH);
            int codedH = fmt.getInteger(MediaFormat.KEY_HEIGHT);
            int cropL = getInt(fmt, "crop-left", 0), cropR = getInt(fmt, "crop-right", 0);
            int cropT = getInt(fmt, "crop-top", 0), cropB = getInt(fmt, "crop-bottom", 0);
            int rawW = Math.max(2, codedW - cropL - cropR);
            int rawH = Math.max(2, codedH - cropT - cropB);
            int rotation = getInt(fmt, MediaFormat.KEY_ROTATION, 0);
            rotation = ((rotation % 360) + 360) % 360;
            rotation = ((rotation + 45) / 90 * 90) % 360;

            // ---- 编码器
            MediaFormat efmt = MediaFormat.createVideoFormat("video/avc", W, H);
            efmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            efmt.setInteger(MediaFormat.KEY_BIT_RATE, o.vertical ? 9_000_000 : 10_000_000);
            efmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            efmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            enc = MediaCodec.createEncoderByType("video/avc");
            enc.configure(efmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = enc.createInputSurface();
            enc.start();
            muxer = new MediaMuxer(o.outVideo.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            // ---- EGL
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) {
                eglDisplay = EGL14.EGL_NO_DISPLAY;
                throw new IOException("设备不支持 OpenGL ES 渲染（EGL 初始化失败）");
            }
            int[] cfgAttr = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numCfg = new int[1];
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttr, 0, configs, 0, 1, numCfg, 0) || numCfg[0] <= 0) {
                throw new IOException("设备不支持视频编码渲染（EGL 配置失败）");
            }
            int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
            if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) throw new IOException("创建 OpenGL 上下文失败");
            int[] surfAttr = {EGL14.EGL_NONE};
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], inputSurface, surfAttr, 0);
            if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) throw new IOException("创建渲染表面失败");
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw new IOException("绑定渲染上下文失败");
            }
            GLES20.glViewport(0, 0, W, H);

            progExternal = linkProgram(VS_SIMPLE, FS_EXTERNAL);
            progBitmap = linkProgram(VS_SIMPLE, FS_BITMAP);
            progSolid = linkProgram(VS_SIMPLE, FS_SOLID);

            // ---- 干净的深色电影感背景（不再把原画面放大虚化垫在背后，避免“画面重叠”）
            bgBmp = buildBackgroundBitmap(W, H);
            {
                int[] t2 = new int[1];
                GLES20.glGenTextures(1, t2, 0);
                bgTex = t2[0];
                Overlay.setup2DTexture(bgTex);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTex);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bgBmp, 0);
            }

            // ---- 外部纹理 + SurfaceTexture + 解码器
            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            extTex = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, extTex);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            st = new SurfaceTexture(extTex);
            st.setDefaultBufferSize(codedW, codedH);
            decoderSurface = new Surface(st);
            final Object frameLock = new Object();
            final boolean[] frameReady = {false};
            st.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                @Override public void onFrameAvailable(SurfaceTexture surfaceTexture) {
                    synchronized (frameLock) {
                        frameReady[0] = true;
                        frameLock.notifyAll();
                    }
                }
            });

            dec = MediaCodec.createDecoderByType(vMime);
            dec.configure(fmt, decoderSurface, null, 0);
            dec.start();

            float[] stMatrix = new float[16];

            // 画布与源视频比例一致（如「跟原片大小」）时铺满画面、不偏移不裁切；其它画幅才按竖屏上移/横屏居中适配
            int dispW = (rotation % 180 == 0) ? rawW : rawH;
            int dispH = (rotation % 180 == 0) ? rawH : rawW;
            float srcAspect = dispW / (float) Math.max(1, dispH);
            float outAspect = W / (float) Math.max(1, H);
            boolean aspectMatch = Math.abs(srcAspect - outAspect) / Math.max(0.01f, srcAspect) < 0.015f;
            float mainCy = aspectMatch ? 0.0f : (o.vertical ? 0.10f : 0.0f);
            Quad mainQuad = makeExternalQuad(W, H, rawW, rawH, rotation, aspectMatch, mainCy);
            // 原片画面在成片画布中的实际显示区域：把原文字幕在源画面里的纵向位置换算成画布坐标，
            // 竖屏 9:16 强制输出横屏片源时，解说字幕也会压在画面里的原文字幕上，而不是掉到下方黑边里
            float capSrcFrac = (o.captionCenterFrac > 0.58f && o.captionCenterFrac < 0.985f) ? o.captionCenterFrac : 0.925f;
            float capSrcHeight = (o.captionBandHeightFrac > 0.02f && o.captionBandHeightFrac < 0.14f) ? o.captionBandHeightFrac : 0.07f;
            float dispPxH;
            if (aspectMatch) {
                dispPxH = H;
            } else if (srcAspect > outAspect) {
                dispPxH = W / srcAspect;
            } else {
                dispPxH = H;
            }
            float rectCenterPxY = H / 2f - mainCy * (H / 2f);
            float rectTop = rectCenterPxY - dispPxH / 2f;
            float capCanvasFrac = (rectTop + dispPxH * capSrcFrac) / Math.max(1f, H);
            if (capCanvasFrac < 0.04f) capCanvasFrac = 0.04f;
            if (capCanvasFrac > 0.975f) capCanvasFrac = 0.975f;
            // 原片文字带映射到画布后的高度：用于把暗影盖板做得足够高，完全盖住原文字幕
            float capCanvasHeightFrac = (dispPxH * capSrcHeight) / Math.max(1f, H);
            overlay = new Overlay(W, H, o.vertical, o.cues, o.title, capCanvasFrac, capCanvasHeightFrac);
            Quad fullBitmap = fullBitmapQuad();
            int barHpx = Math.max(5, Math.round((o.vertical ? 7f : 6f) * Math.min(W, H) / 1080f));
            float barY0 = -1f;
            float barY1 = -1f + 2f * barHpx / H;
            Quad barBg = rectQuad(-1f, barY0, 1f, barY1);

            long totalFramesEst = Math.max(1, Math.round(o.totalMs / 1000.0 * FPS));

            // ---- 解码 + 渲染主循环
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            boolean hasFrame = false;
            long firstPts = Long.MIN_VALUE;
            long lastOutPts = -1;
            int idle = 0;
            int rendered = 0;
            final long frameDurUs = 1_000_000L / FPS;

            while (!outputDone) {
                if (cancel != null) cancel.check();
                if (!inputDone) {
                    int inIdx = dec.dequeueInputBuffer(0);
                    if (inIdx >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(inIdx);
                        int size = ib == null ? -1 : ex.readSampleData(ib, 0);
                        if (size < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long sp = ex.getSampleTime();
                            dec.queueInputBuffer(inIdx, 0, size, sp < 0 ? 0 : sp, 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = dec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    idle++;
                    if (idle > 600) throw new IOException("视频解码超时，可能是不支持的视频编码");
                    continue;
                }
                idle = 0;
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (outIdx < 0) continue;
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (info.size > 0) {
                    long rawPts = info.presentationTimeUs;
                    if (firstPts == Long.MIN_VALUE) firstPts = rawPts;
                    long normPts = rawPts - firstPts;
                    if (normPts < 0) normPts = 0;
                    if (normPts >= totalUs) {
                        dec.releaseOutputBuffer(outIdx, false);
                        outputDone = true;
                        continue;
                    }
                    synchronized (frameLock) { frameReady[0] = false; }
                    dec.releaseOutputBuffer(outIdx, true);
                    synchronized (frameLock) {
                        long deadline = SystemClock.uptimeMillis() + 6000;
                        while (!frameReady[0]) {
                            long wait = deadline - SystemClock.uptimeMillis();
                            if (wait <= 0) throw new IOException("等待视频帧超时");
                            frameLock.wait(wait);
                        }
                    }
                    st.updateTexImage();
                    st.getTransformMatrix(stMatrix);
                    hasFrame = true;
                    long pts = Math.max(normPts, lastOutPts + 1);
                    renderFrame(o, overlay, progExternal, progBitmap, progSolid,
                            mainQuad, fullBitmap, barBg, barY0, barY1, barHpx,
                            stMatrix, extTex, bgTex, pts, overlay.cueAt(pts / 1000L));
                    swapAndDrain(eglDisplay, eglSurface, enc, muxer, info, pts, ts);
                    lastOutPts = pts;
                    rendered++;
                    if (rendered % 12 == 0 && cb != null) {
                        int pct = (int) Math.min(99, Math.round(rendered * 100.0 / totalFramesEst));
                        cb.onProgress(pct, "正在渲染画面与字幕 " + Math.min(100, (int) Math.round(rendered * 100.0 / totalFramesEst)) + "%");
                    }
                } else {
                    dec.releaseOutputBuffer(outIdx, false);
                }
                if (eos) outputDone = true;
            }

            if (!hasFrame) throw new IOException("未能从视频中解码出画面");

            // ---- 源视频播完后定格最后一帧，直到旁白结束
            long holdPts = lastOutPts + frameDurUs;
            int guard = 0;
            while (holdPts < totalUs - 1000L && guard++ < 30 * 400) {
                if (cancel != null) cancel.check();
                renderFrame(o, overlay, progExternal, progBitmap, progSolid,
                        mainQuad, fullBitmap, barBg, barY0, barY1, barHpx,
                        stMatrix, extTex, bgTex, holdPts, overlay.cueAt(holdPts / 1000L));
                swapAndDrain(eglDisplay, eglSurface, enc, muxer, info, holdPts, ts);
                lastOutPts = holdPts;
                rendered++;
                holdPts += frameDurUs;
                if (rendered % 12 == 0 && cb != null) {
                    int pct = (int) Math.min(99, Math.round(rendered * 100.0 / totalFramesEst));
                    cb.onProgress(pct, "正在渲染画面与字幕 " + Math.min(100, (int) Math.round(rendered * 100.0 / totalFramesEst)) + "%");
                }
            }

            // ---- 结束编码
            drainEncoder(enc, muxer, info, true, ts);
            if (!ts.started) throw new IOException("视频编码器没有输出有效画面");
            muxer.stop();
            ts.started = false;
            success = true;
            if (cb != null) cb.onProgress(100, "画面渲染完成");
        } finally {
            try { if (dec != null) { dec.stop(); dec.release(); } } catch (Throwable ignored) {}
            try { if (st != null) st.release(); } catch (Throwable ignored) {}
            try { if (decoderSurface != null) decoderSurface.release(); } catch (Throwable ignored) {}
            try { if (overlay != null) { overlay.overlayBmp.recycle(); overlay.titleBmp.recycle(); } } catch (Throwable ignored) {}
            try { if (bgBmp != null) bgBmp.recycle(); } catch (Throwable ignored) {}
            try {
                if (overlay != null) {
                    int[] t = {overlay.overlayTex, overlay.titleTex};
                    GLES20.glDeleteTextures(2, t, 0);
                }
                if (extTex >= 0) GLES20.glDeleteTextures(1, new int[]{extTex}, 0);
                if (bgTex >= 0) GLES20.glDeleteTextures(1, new int[]{bgTex}, 0);
                if (progExternal != null) GLES20.glDeleteProgram(progExternal.id);
                if (progBitmap != null) GLES20.glDeleteProgram(progBitmap.id);
                if (progSolid != null) GLES20.glDeleteProgram(progSolid.id);
            } catch (Throwable ignored) {}
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                try {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                    EGL14.eglReleaseThread();
                    EGL14.eglTerminate(eglDisplay);
                } catch (Throwable ignored) {}
            }
            try { if (enc != null) { enc.stop(); enc.release(); } } catch (Throwable ignored) {}
            try { if (inputSurface != null) inputSurface.release(); } catch (Throwable ignored) {}
            if (muxer != null) {
                if (ts.started) { try { muxer.stop(); } catch (Throwable ignored) {} }
                try { muxer.release(); } catch (Throwable ignored) {}
            }
            try { ex.release(); } catch (Throwable ignored) {}
            if (!success) {
                try { o.outVideo.delete(); } catch (Throwable ignored) {}
            }
        }
    }

    private static int getInt(MediaFormat f, String key, int def) {
        try {
            if (f.containsKey(key)) return f.getInteger(key);
        } catch (Throwable ignored) {}
        return def;
    }

    /** 生成竖屏 / 横屏通用的深色电影感背景：深蓝黑渐变 + 中心暖色氛围光，绝不重复原画面。 */
    private static Bitmap buildBackgroundBitmap(int W, int H) {
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 0, H,
                new int[]{0xFF171522, 0xFF0B0B12, 0xFF0E0B09},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, p);
        p.setShader(new RadialGradient(W * 0.5f, H * 0.42f, W * 0.95f,
                new int[]{0x38FFB648, 0x127A5CFF, 0x00000000},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, p);
        p.setShader(new LinearGradient(0, H * 0.58f, 0, H,
                new int[]{0x00000000, 0x5C000000, 0xCC000000},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, H * 0.58f, W, H, p);
        return bmp;
    }

    private static void renderFrame(Options o, Overlay overlay, Program pExt, Program pBmp, Program pSolid,
                                    Quad mainQuad, Quad fullBitmap, Quad barBg, float barY0, float barY1, int barHpx,
                                    float[] stMatrix, int extTex, int bgTex, long ptsUs, int cueIdx) {
        int W = o.outW, H = o.outH;
        GLES20.glViewport(0, 0, W, H);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        // 1. 背景：干净的深色渐变 + 暖光，画面之间不会互相叠影
        drawBitmap(pBmp, fullBitmap, bgTex, 1f);
        // 2. 主画面：保持原始比例，清晰居中（竖屏略偏上）
        drawExternal(pExt, mainQuad, stMatrix, extTex, 0f, 0f);
        // 3. 字幕（只有底部居中字幕，不再叠加标题卡和任何水印）
        overlay.updateCue(cueIdx);
        drawBitmap(pBmp, fullBitmap, overlay.overlayTex, 1f);
        // 4. 底部进度条
        drawSolid(pSolid, barBg, 1f, 1f, 1f, 0.22f);
        float prog = Math.max(0f, Math.min(1f, ptsUs / (o.totalMs * 1000f)));
        if (prog > 0.001f) {
            Quad fill = rectQuad(-1f, barY0, -1f + 2f * prog, barY1);
            drawSolid(pSolid, fill, 1f, 0.714f, 0.282f, 1f);
        }
    }

    private static final class TrackState { boolean started; int track = -1; }

    private static void swapAndDrain(EGLDisplay display, EGLSurface surface, MediaCodec enc,
                                     MediaMuxer muxer, MediaCodec.BufferInfo info, long ptsUs, TrackState ts) throws Exception {
        EGLExt.eglPresentationTimeANDROID(display, surface, ptsUs * 1000L);
        if (!EGL14.eglSwapBuffers(display, surface)) throw new IOException("画面输出失败（eglSwapBuffers）");
        drainEncoder(enc, muxer, info, false, ts);
    }

    private static void drainEncoder(MediaCodec enc, MediaMuxer muxer, MediaCodec.BufferInfo info,
                                     boolean endOfStream, TrackState st) throws IOException {
        if (endOfStream) enc.signalEndOfInputStream();
        int guard = 0;
        while (true) {
            int outIdx = enc.dequeueOutputBuffer(info, endOfStream ? 10000 : 0);
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return;
                if (++guard > 600) throw new IOException("视频编码器结束超时");
                continue;
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (st.track < 0) {
                    MediaFormat of = enc.getOutputFormat();
                    st.track = muxer.addTrack(of);
                    muxer.start();
                    st.started = true;
                }
                continue;
            }
            if (outIdx >= 0) {
                ByteBuffer ob = enc.getOutputBuffer(outIdx);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                if (info.size > 0 && st.started && ob != null) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    muxer.writeSampleData(st.track, ob, info);
                }
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                enc.releaseOutputBuffer(outIdx, false);
                if (eos) return;
            }
        }
    }
}
