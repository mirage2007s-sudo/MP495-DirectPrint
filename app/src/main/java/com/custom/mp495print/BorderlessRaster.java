package com.custom.mp495print;

import java.io.ByteArrayOutputStream;

/**
 * Печать без полей "как драйвер Canon": растр строится здесь, а не в Gutenprint.
 *
 * Всё взято из захватов драйвера Canon (печать без полей, обычная бумага):
 *  - заголовок задания байт в байт (цвет, стандарт, 600 dpi, только C, M, Y - чёрный без полей не печатает);
 *  - окно печати 5093 x 7182 точек с началом -66/-47 (вылет за край листа ~2.8 / 2.0 мм);
 *  - в команде ESC(F по 8 строк, каждая строка PackBits без хвостовых нулей и с 0x80 в конце;
 *    C и M по 2 бита на точку (драйвер ставит только код 01), Y - 1 бит;
 *  - сколько точек каждой краски драйвер ставит для данного цвета - подобрано по захватам
 *    (одна и та же картинка в цвете и в монохроме, сравнение с исходником, R2 ~ 0.9).
 */
final class BorderlessRaster {

    interface Rows {
        int width();
        int height();
        /** Пиксели строки y источника в формате ARGB. */
        void row(int y, int[] out);
    }

    static final int W = 5093, H = 7182;
    private static final int S1 = (W + 7) / 8;         // 637 байт: строка Y
    private static final int S2 = (W * 2 + 7) / 8;     // 1274 байт: строка C/M

    // нейтральная (серая) часть: доля точек C, M, Y от "темноты" d: a*d + b*d^2 + c*d^3
    private static final double[][] NEUTRAL = {
            {0.1256, 0.8281, -0.3353},
            {0.0688, 0.6962, -0.1487},
            {0.0569, 0.3773, -0.2128}};
    // цветная добавка каждой краски от своей "чистой" составляющей x: a*x + b*x^2
    private static final double[][] CHROMA = {
            {0.4639, 0.2763},
            {0.1962, 0.6921},
            {0.4212, -0.1078}};

    private static byte[] hex(String h) {
        String[] p = h.trim().split("\\s+");
        byte[] r = new byte[p.length];
        for (int i = 0; i < p.length; i++) r[i] = (byte) Integer.parseInt(p[i], 16);
        return r;
    }

    private static void cmd(ByteArrayOutputStream o, char c, byte[] body) {
        o.write(0x1b); o.write(0x28); o.write(c);
        o.write(body.length & 0xff); o.write((body.length >> 8) & 0xff);
        o.write(body, 0, body.length);
    }

    /** Заголовок растра как у драйвера Canon без полей (порядок команд тоже как у него). */
    static byte[] header(boolean photo) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        cmd(o, 'T', hex("03 04 04"));
        cmd(o, 'b', hex("01"));
        cmd(o, 'c', new byte[]{0x30, (byte) (photo ? 0x05 : 0x00), 0x02});
        cmd(o, 'd', hex("02 58 02 58"));
        cmd(o, 't', hex("80 80 01 02 00 03 02 00 03 01 00 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00"));
        cmd(o, 'p', hex("00 00 00 00 00 00 00 00 00 00 00 00 02 58 ff ff ff be ff ff ff d1 00 00 13 e5 00 00 1c 0e 00 00 00 00 00 00 00 00 00 00 13 61 00 00 1b 68"));
        cmd(o, 'P', new byte[]{0x00, 0x03, 0x00, (byte) (photo ? 0x16 : 0x00), 0x02, 0x00, 0x01, 0x00});
        cmd(o, 'l', new byte[]{0x34, (byte) (photo ? 0x05 : 0x00), 0x00});
        cmd(o, 'q', hex("01"));
        cmd(o, 'b', hex("01"));
        cmd(o, 'I', hex("01"));
        cmd(o, 'J', hex("08"));
        cmd(o, 'e', hex("00 01"));
        cmd(o, 'L', new byte[]{'C', 'M', 'Y'});
        return o.toByteArray();
    }

    /**
     * "Ярче": во сколько раз больше точек каждой краски кладёт драйвер Canon при печати С полями
     * (тот же участок той же картинки, цвет, обычное качество): C 0.39/0.21, M 0.12/0.07, Y 0.18/0.08.
     */
    private static final double[] BOOST = {1.84, 1.69, 2.26};

    /** Доли точек C, M, Y (0..1) для цвета r, g, b (0..1). */
    static void inks(double r, double g, double b, double[] out) {
        inks(r, g, b, out, false);
    }

    static void inks(double r, double g, double b, double[] out, boolean boost) {
        double ic = 1 - r, im = 1 - g, iy = 1 - b;
        double k = Math.min(ic, Math.min(im, iy));
        double[] x = {ic - k, im - k, iy - k};
        for (int i = 0; i < 3; i++) {
            double v = NEUTRAL[i][0] * k + NEUTRAL[i][1] * k * k + NEUTRAL[i][2] * k * k * k
                    + CHROMA[i][0] * x[i] + CHROMA[i][1] * x[i] * x[i];
            if (boost) v *= BOOST[i];
            out[i] = v < 0 ? 0 : (v > 1 ? 1 : v);
        }
    }

    /**
     * Строит заголовок и все строки растра. Источник растягивается на всё окно печати
     * (как у драйвера: края уходят за лист). Растрирование - диффузия ошибки (Floyd-Steinberg, змейкой).
     */
    static byte[] build(Rows src) {
        return build(src, false, false);
    }

    static byte[] build(Rows src, boolean photo, boolean boost) {
        int sw = src.width(), sh = src.height();
        int[] xmap = new int[W];
        for (int x = 0; x < W; x++) xmap[x] = Math.min(sw - 1, (int) ((x + 0.5) * sw / W));
        int[] argb = new int[sw];
        float[][] cov = new float[3][sw];   // доли красок для текущей строки источника
        int cachedRow = -1;
        float[][] err = new float[3][W + 2], errNext = new float[3][W + 2];
        double[] t = new double[3];

        ByteArrayOutputStream out = new ByteArrayOutputStream(8 << 20);
        byte[] hd = header(photo);
        out.write(hd, 0, hd.length);

        byte[][] cl = new byte[8][S2], ml = new byte[8][S2], yl = new byte[8][S1];
        int linesInBand = 0;
        for (int y = 0; y < H; y++) {
            int sy = Math.min(sh - 1, (int) ((y + 0.5) * sh / H));
            if (sy != cachedRow) {
                src.row(sy, argb);
                for (int i = 0; i < sw; i++) {
                    int p = argb[i];
                    inks(((p >> 16) & 0xff) / 255.0, ((p >> 8) & 0xff) / 255.0, (p & 0xff) / 255.0, t, boost);
                    cov[0][i] = (float) t[0]; cov[1][i] = (float) t[1]; cov[2][i] = (float) t[2];
                }
                cachedRow = sy;
            }
            byte[] c2 = cl[linesInBand], m2 = ml[linesInBand], y1 = yl[linesInBand];
            java.util.Arrays.fill(c2, (byte) 0);
            java.util.Arrays.fill(m2, (byte) 0);
            java.util.Arrays.fill(y1, (byte) 0);
            boolean ltr = (y & 1) == 0;
            for (int n = 0; n < W; n++) {
                int x = ltr ? n : W - 1 - n;
                int sx = xmap[x];
                int dir = ltr ? 1 : -1;
                for (int ch = 0; ch < 3; ch++) {
                    float v = cov[ch][sx] + err[ch][x + 1];
                    boolean dot = v >= 0.5f;
                    float e = v - (dot ? 1f : 0f);
                    // Floyd-Steinberg: 7/16 вперёд, 3/16, 5/16, 1/16 на следующую строку
                    err[ch][x + 1 + dir] += e * 0.4375f;
                    errNext[ch][x + 1 - dir] += e * 0.1875f;
                    errNext[ch][x + 1] += e * 0.3125f;
                    errNext[ch][x + 1 + dir] += e * 0.0625f;
                    if (dot) {
                        if (ch == 2) y1[x >> 3] |= (byte) (0x80 >> (x & 7));
                        else {
                            byte[] l = ch == 0 ? c2 : m2;
                            l[x >> 2] |= (byte) (1 << (6 - 2 * (x & 3)));   // код 01
                        }
                    }
                }
            }
            for (int ch = 0; ch < 3; ch++) {
                float[] tmp = err[ch]; err[ch] = errNext[ch]; errNext[ch] = tmp;
                java.util.Arrays.fill(errNext[ch], 0f);
            }
            linesInBand++;
            if (linesInBand == 8 || y == H - 1) {
                writeBand(out, cl, linesInBand);
                writeBand(out, ml, linesInBand);
                writeBand(out, yl, linesInBand);
                linesInBand = 0;
            }
        }
        return out.toByteArray();
    }

    private static void writeBand(ByteArrayOutputStream out, byte[][] lines, int n) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int l = 0; l < n; l++) {
            byte[] r = lines[l];
            int e = r.length;
            while (e > 0 && r[e - 1] == 0) e--;
            if (e > 0) packBits(r, e, body);
            body.write(0x80);
        }
        byte[] b = body.toByteArray();
        cmd(out, 'F', b);
    }

    private static void packBits(byte[] r, int n, ByteArrayOutputStream o) {
        int i = 0;
        while (i < n) {
            int run = 1;
            while (i + run < n && run < 128 && r[i + run] == r[i]) run++;
            if (run >= 2) {
                o.write(257 - run);
                o.write(r[i] & 0xff);
                i += run;
            } else {
                int j = i;
                while (j < n && j - i < 128 && !(j + 1 < n && r[j] == r[j + 1])) j++;
                if (j == i) j = i + 1;
                o.write(j - i - 1);
                o.write(r, i, j - i);
                i = j;
            }
        }
    }
}
