package com.custom.mp495print;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Печать на Canon PIXMA (MP495 и подобные) по Wi-Fi так же, как это делает Canon PRINT.
 * Последовательность восстановлена из перехвата трафика Canon PRINT -> MP495:
 * принтер принимает готовый JPEG через XML-команды Canon IVEC поверх BJNP (TCP 8611).
 *
 * UDP:  JOB_DETAILS (0x10) -> session id;  в конце CLOSE (0x11).
 * TCP:  0x14 (настройка), 0x21 (отправка команды/данных, ответ = число принятых байт),
 *       0x20 (чтение очередного ответа принтера - XML).
 */
final class CanonIvec {

    interface Progress { void update(String s); }

    static final int DEFAULT_PORT = 8611;
    private static volatile boolean cancelRequested = false;

    /** Просит текущую печать прерваться (проверяется между пакетами). */
    static void requestCancel() { cancelRequested = true; }

    private void checkCancel() throws IOException {
        if (cancelRequested) throw new IOException("печать прервана пользователем");
    }

    private static final String HDR = "<?xml version=\"1.0\" encoding=\"utf-8\" ?>";
    private static final String NS = "xmlns:ivec=\"http://www.canon.com/ns/cmd/2008/07/common/\"";
    private static final String NS_VCN = " xmlns:vcn=\"http://www.canon.com/ns/cmd/2008/07/canon/\"";
    private static final AtomicInteger JOB_COUNTER = new AtomicInteger(1);

    static String nextJobId() {
        return String.format(Locale.US, "%08d", JOB_COUNTER.getAndIncrement());
    }

    private final String ip;
    private final int port;
    private final Progress progress;
    private Socket sock;
    private InputStream in;
    private OutputStream out;
    private int seq = 3;       // как у Canon PRINT: UDP JOB_DETAILS = 2, TCP-кадры с 3
    private int session = 0;
    private String lastStatus = "";
    private String lastDetail = "";
    private String lastInk = "";
    private final StringBuilder notes = new StringBuilder();

    private CanonIvec(String ip, int port, Progress progress) {
        this.ip = ip;
        this.port = port;
        this.progress = progress;
    }

    /** Печатает один JPEG как одну страницу. Возвращает "OK: ..." или "ERR: ...". */
    static String printJpeg(String ip, byte[] jpeg, String jobId, String paperSize, String paperType,
                            Progress progress) {
        return printJpeg(ip, DEFAULT_PORT, jpeg, jobId, paperSize, paperType, progress);
    }

    static String printJpeg(String ip, int port, byte[] jpeg, String jobId, String paperSize,
                            String paperType, Progress progress) {
        cancelRequested = false;
        CanonIvec c = new CanonIvec(ip, port, progress);
        boolean jobOpen = false;
        try {
            c.say("Соединение с принтером...");
            c.openSession();
            c.note("session id = " + c.session);

            // 1) пробный цикл: перевод принтера в режим IVEC и установка времени (как у Canon PRINT)
            c.command(startJob(jobId));
            jobOpen = true;
            c.waitFor("StartJob", 10000, 40);
            c.command(modeShift(jobId));
            c.waitFor("VendorCmd", 10000, 40);
            c.sendRaw(bjlSetTime());
            c.poll();
            c.poll();
            c.command(endJob(jobId));
            c.waitFor("EndJob", 10000, 40);
            jobOpen = false;

            // 2) настоящее задание
            c.command(startJob(jobId));
            jobOpen = true;
            c.waitFor("StartJob", 10000, 40);
            c.command(setConfiguration(jobId, paperSize, paperType));
            c.waitFor("SetConfiguration", 10000, 40);
            c.command(sendData(jobId, jpeg.length));
            c.sendData(jpeg);
            c.waitFor("SendData", 60000, 100);
            c.say("Принтер в работе...");
            c.command(endJob(jobId));
            c.waitFor("EndJob", 300000, 500);
            jobOpen = false;
            c.close();
            return "OK: страница напечатана (" + jpeg.length / 1024 + " КБ JPEG)" + c.summary();
        } catch (Throwable t) {
            if (cancelRequested) {
                // как Canon PRINT: команда BJNP 0x31 (отмена задания), затем закрытие соединения
                try { c.exchange(0x31, new byte[0]); c.note("отправлена команда отмены (0x31)"); } catch (Throwable ignored) { }
            } else if (jobOpen) {
                try { c.command(endJob(jobId)); } catch (Throwable ignored) { }
            }
            c.close();
            return "ERR: " + t.getMessage() + c.summary();
        } finally {
            c.closeSocket();
        }
    }

    /** Печатает готовый растровый поток Canon (BJRaster3) как драйвер Windows: StartJob, ModeShift, BJL, поток, EndJob. */
    static String printRaster(String ip, byte[] stream, int qualityLevel, boolean mono, boolean photo, boolean pageWhite, String jobId, Progress progress) {
        cancelRequested = false;
        CanonIvec c = new CanonIvec(ip, DEFAULT_PORT, progress);
        boolean jobOpen = false;
        try {
            // убираем из потока Gutenprint всё, что идёт после XML (EndJob шлём сами)
            int cut = stream.length;
            for (int i = Math.max(0, stream.length - 2000); i + 5 < stream.length; i++) {
                if (stream[i] == '<' && stream[i + 1] == '?' && stream[i + 2] == 'x' && stream[i + 3] == 'm' && stream[i + 4] == 'l') {
                    cut = i;
                    break;
                }
            }
            if (cut < stream.length) {
                byte[] t = new byte[cut];
                System.arraycopy(stream, 0, t, 0, cut);
                c.note("отрезан XML в конце потока: " + (stream.length - cut) + " байт");
                stream = t;
            }
            if (rasterReady) {
                c.note("без полей: растр построен в программе по образцу драйвера Canon (CMY, 600 dpi, окно 5093x7182)");
            } else {
                stream = patchRasterHeader(stream, qualityLevel, mono, photo, c);
                if (!mono) stream = processColorRows(stream, borderless, c);
            }
            StringBuilder head = new StringBuilder();
            for (int i = 0; i < Math.min(48, stream.length); i++) head.append(String.format(Locale.US, "%02x ", stream[i] & 0xff));
            c.note("начало потока: " + head);
            c.say("Соединение с принтером...");
            c.openSession();
            c.command(startJob(jobId));
            jobOpen = true;
            c.waitFor("StartJob", 10000, 40);
            c.command(modeShift(jobId));
            c.waitFor("VendorCmd", 10000, 40);
            c.sendRaw(bjlSetTime());
            c.poll();
            c.sendRaw(bjlText("SetSilent=OFF"));
            c.poll();
            final int maxChunk = 65536; // как драйвер Windows: кадры по 64 КБ
            int chunk = maxChunk;
            int pos = 0, k = 0;
            while (pos < stream.length) {
                c.checkCancel();
                int n = Math.min(chunk, stream.length - pos);
                byte[] part = new byte[n];
                System.arraycopy(stream, pos, part, 0, n);
                byte[] ack = c.exchange(0x21, part);
                int accepted = n;
                if (ack.length == 4) {
                    accepted = ((ack[0] & 0xff) << 24) | ((ack[1] & 0xff) << 16) | ((ack[2] & 0xff) << 8) | (ack[3] & 0xff);
                }
                if (accepted <= 0) {
                    // буфер принтера полон: не гоним 64 КБ впустую, ждём и пробуем маленькими порциями
                    chunk = 2048;
                    c.poll();
                    sleep(150);
                    continue;
                }
                if (accepted >= n && chunk < maxChunk) chunk = Math.min(maxChunk, chunk * 2);
                else if (accepted < n) chunk = Math.max(2048, accepted);
                pos += Math.min(n, accepted);
                if (++k % 4 == 0) {
                    c.poll();
                    c.say("Отправка на принтер: " + (int) ((long) pos * 100 / stream.length) + "%");
                }
            }
            c.say("Принтер в работе...");
            c.command(endJob(jobId));
            c.waitFor("EndJob", 300000, 500);
            jobOpen = false;
            c.close();
            return "OK: страница напечатана растром (" + stream.length / 1024 + " КБ)" + c.summary();
        } catch (Throwable t) {
            if (cancelRequested) {
                // как Canon PRINT: команда BJNP 0x31 (отмена задания), затем закрытие соединения
                try { c.exchange(0x31, new byte[0]); c.note("отправлена команда отмены (0x31)"); } catch (Throwable ignored) { }
            } else if (jobOpen) {
                try { c.command(endJob(jobId)); } catch (Throwable ignored) { }
            }
            c.close();
            return "ERR: " + t.getMessage() + c.summary();
        } finally {
            c.closeSocket();
        }
    }

    // ---- PackBits (формат строк ESC(F) ----
    private static byte[] unpack(byte[] d, int off, int len) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int i = off, end = off + len;
        while (i < end) {
            int n = d[i++] & 0xff;
            if (n < 128) {
                int k = Math.min(n + 1, end - i);
                o.write(d, i, k);
                i += k;
            } else if (n > 128) {
                if (i >= end) break;
                int v = d[i++] & 0xff;
                for (int k = 0; k < 257 - n; k++) o.write(v);
            }
        }
        return o.toByteArray();
    }

    private static byte[] pack(byte[] r, int n) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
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
        return o.toByteArray();
    }

    // ---- Строки растра ESC(F: в одной команде до 8 строк, каждая строка сжата PackBits
    //      и ЗАКАНЧИВАЕТСЯ байтом 0x80 (так у драйвера Canon и у Gutenprint); хвостовые нули строки опускаются.

    /** Разбирает данные одной команды ESC(F на строки (распакованные, без хвостовых нулей). */
    private static java.util.ArrayList<byte[]> splitLines(byte[] d, int off, int len) {
        java.util.ArrayList<byte[]> lines = new java.util.ArrayList<>();
        ByteArrayOutputStream cur = new ByteArrayOutputStream();
        boolean open = false;
        int i = off, end = off + len;
        while (i < end) {
            int n = d[i++] & 0xff;
            if (n == 128) {
                lines.add(cur.toByteArray());
                cur.reset();
                open = false;
            } else if (n < 128) {
                int k = Math.min(n + 1, end - i);
                cur.write(d, i, k);
                i += k;
                open = true;
            } else {
                if (i >= end) break;
                int v = d[i++] & 0xff;
                for (int k = 0; k < 257 - n; k++) cur.write(v);
                open = true;
            }
        }
        if (open) lines.add(cur.toByteArray());
        return lines;
    }

    /** Собирает команду ESC(F из строк: каждая строка без хвостовых нулей, PackBits, затем 0x80. */
    private static void writeLines(ByteArrayOutputStream out, java.util.List<byte[]> lines) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] l : lines) {
            int e = l.length;
            while (e > 0 && l[e - 1] == 0) e--;
            if (e > 0) {
                byte[] p = pack(l, e);
                body.write(p, 0, p.length);
            }
            body.write(0x80);
        }
        writeCmd(out, 'F', body.toByteArray());
    }

    private static byte[] fit(byte[] l, int n) {
        return l.length == n ? l : java.util.Arrays.copyOf(l, n);
    }

    /** Маска 8 точек (бит 7 = первая), у которых в 2-битной строке код != 0; байт i 1-битной строки = байты 2i, 2i+1. */
    private static int occ2(byte[] p, int i) {
        int m = 0;
        for (int half = 0; half < 2; half++) {
            int v = p[2 * i + half] & 0xff;
            for (int bit = 0; bit < 4; bit++) if (((v >> (6 - 2 * bit)) & 3) != 0) m |= 0x80 >> (half * 4 + bit);
        }
        return m;
    }

    /** Для точек kb (байт i 1-битной строки) ставит в 2-битной строке код 01, если там пусто. */
    private static void setLevel1(byte[] p, int i, int kb) {
        if (kb == 0) return;
        for (int half = 0; half < 2; half++) {
            int v = p[2 * i + half] & 0xff;
            for (int bit = 0; bit < 4; bit++) {
                if ((kb & (0x80 >> (half * 4 + bit))) == 0) continue;
                int sh = 6 - 2 * bit;
                if (((v >> sh) & 3) == 0) v |= 1 << sh;
            }
            p[2 * i + half] = (byte) v;
        }
    }

    /**
     * Обработка цветного (CMYK) растра Gutenprint, построчно с учётом разделителей 0x80:
     *  - определение полярности K (при необходимости инверсия K);
     *  - без полей: как драйвер Canon - чёрный переносится в C, M (код 01) и Y (через точку), K-строки убираются,
     *    ESC(L = CMY, ESC(t как у драйвера, ширина окна ESC(p кратна 8, отрицательная подача ESC(e -> 00 01.
     */
    private static byte[] processColorRows(byte[] st, boolean borderless, CanonIvec c) {
        final byte[] T_BL = hex("80 80 01 02 00 03 02 00 03 01 00 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00");
        try {
            int first = -1;
            for (int i = 0; i + 3 < st.length; i++) {
                if ((st[i] & 0xff) == 0x1b && st[i + 1] == 0x28 && (st[i + 2] == 't' || st[i + 2] == 'L')) { first = i; break; }
            }
            if (first < 0) { c.note("растр: заголовок не найден"); return st; }
            // проход 1: команды, ширина окна, группы строк CMYK
            java.util.ArrayList<int[]> cmds = new java.util.ArrayList<>(); // {off, len, cmd}
            int o = first, pWidth = -1, planes = 0;
            boolean cmyk = false;
            while (o + 5 <= st.length && (st[o] & 0xff) == 0x1b && st[o + 1] == 0x28) {
                int cmd = st[o + 2] & 0xff;
                int len = (st[o + 3] & 0xff) | ((st[o + 4] & 0xff) << 8);
                if (o + 5 + len > st.length) break;
                if (cmd == 'p' && len >= 26) pWidth = ((st[o + 27] & 0xff) << 24) | ((st[o + 28] & 0xff) << 16) | ((st[o + 29] & 0xff) << 8) | (st[o + 30] & 0xff);
                if (cmd == 'L') { planes = len; if (len == 4) cmyk = true; }
                cmds.add(new int[]{o, len, cmd});
                o += 5 + len;
            }
            int tail = o;
            if (!cmyk) { c.note("растр: набор не CMYK, не трогаю"); return st; }
            if (pWidth <= 0) { c.note("растр: нет ширины в ESC(p, не трогаю"); return st; }
            int outWidth = borderless ? ((pWidth + 7) / 8) * 8 : pWidth;
            int s1 = (outWidth + 7) / 8, s2 = (outWidth * 2 + 7) / 8;
            int s1in = (pWidth + 7) / 8;
            int lastMask = (pWidth % 8 == 0) ? 0xff : (0xff << (8 - pWidth % 8)) & 0xff;

            // проход 2: полярность K по точкам, где C, M, Y пусты
            long kOnes = 0, kTotal = 0, cmyZero = 0, cmyZeroK = 0;
            int kRows = 0;
            {
                int k = 0;
                int[] g = new int[4];
                for (int[] cm : cmds) {
                    if (cm[2] == 'L') { k = 0; continue; }
                    if (cm[2] != 'F') continue;
                    g[k % 4] = cm[0];
                    if (k % 4 == 3) {
                        kRows++;
                        java.util.ArrayList<byte[]>[] L = new java.util.ArrayList[4];
                        for (int z = 0; z < 4; z++) {
                            int off = g[z];
                            int len = (st[off + 3] & 0xff) | ((st[off + 4] & 0xff) << 8);
                            L[z] = splitLines(st, off + 5, len);
                        }
                        for (int l = 0; l < L[3].size(); l++) {
                            byte[] kl = fit(L[3].get(l), s1in);
                            byte[] cl = fit(l < L[0].size() ? L[0].get(l) : new byte[0], 2 * s1in);
                            byte[] ml = fit(l < L[1].size() ? L[1].get(l) : new byte[0], 2 * s1in);
                            byte[] yl = fit(l < L[2].size() ? L[2].get(l) : new byte[0], s1in);
                            for (int i = 0; i < s1in; i++) {
                                int msk = i == s1in - 1 ? lastMask : 0xff;
                                int kv = kl[i] & msk;
                                int z = ~(occ2(cl, i) | occ2(ml, i) | (yl[i] & 0xff)) & msk;
                                kOnes += Integer.bitCount(kv);
                                kTotal += Integer.bitCount(msk);
                                cmyZero += Integer.bitCount(z);
                                cmyZeroK += Integer.bitCount(z & kv);
                            }
                        }
                    }
                    k++;
                }
            }
            double density = kTotal > 0 ? (double) kOnes / kTotal : 0;
            double m = cmyZero > 0 ? (double) cmyZeroK / cmyZero : density;
            boolean inverted = m > 0.5;
            c.note(String.format(Locale.US, "K-плоскость: групп %d, ширина %d точек, плотность %.2f, K на пустых CMY %.2f -> %s",
                    kRows, pWidth, density, m, inverted ? "инвертирую" : "не трогаю"));
            if (!inverted && !borderless) return st;

            // проход 3: запись
            ByteArrayOutputStream out = new ByteArrayOutputStream(st.length);
            out.write(st, 0, first);
            int k = 0, groups = 0, eFix = 0;
            long kInk = 0;
            int[] g = new int[4];
            for (int[] cm : cmds) {
                int off = cm[0], len = cm[1], cmd = cm[2];
                if (cmd == 'F' && planes == 4) {
                    g[k % 4] = off;
                    if (k % 4 == 3) {
                        java.util.ArrayList<byte[]>[] L = new java.util.ArrayList[4];
                        for (int z = 0; z < 4; z++) {
                            int ln = (st[g[z] + 3] & 0xff) | ((st[g[z] + 4] & 0xff) << 8);
                            L[z] = splitLines(st, g[z] + 5, ln);
                        }
                        int nl = Math.max(Math.max(L[0].size(), L[1].size()), Math.max(L[2].size(), L[3].size()));
                        java.util.ArrayList<byte[]> oc = new java.util.ArrayList<>(), om = new java.util.ArrayList<>(),
                                oy = new java.util.ArrayList<>(), ok = new java.util.ArrayList<>();
                        for (int l = 0; l < nl; l++) {
                            byte[] kl = fit(l < L[3].size() ? L[3].get(l) : new byte[0], s1in);
                            if (inverted) {
                                for (int i = 0; i < s1in; i++) kl[i] = (byte) ~kl[i];
                                kl[s1in - 1] = (byte) (kl[s1in - 1] & lastMask);
                            }
                            if (!borderless) { ok.add(kl); continue; }
                            byte[] cl = fit(l < L[0].size() ? L[0].get(l) : new byte[0], s2);
                            byte[] ml = fit(l < L[1].size() ? L[1].get(l) : new byte[0], s2);
                            byte[] yl = fit(l < L[2].size() ? L[2].get(l) : new byte[0], s1);
                            int line = groups * 8 + l;
                            int yMask = (line & 1) == 0 ? 0xAA : 0x55;
                            for (int i = 0; i < Math.min(s1in, s1); i++) {
                                int kb = kl[i] & 0xff;
                                if (kb == 0) continue;
                                kInk += Integer.bitCount(kb);
                                yl[i] |= (byte) (kb & yMask);
                                setLevel1(cl, i, kb);
                                setLevel1(ml, i, kb);
                            }
                            oc.add(cl); om.add(ml); oy.add(yl);
                        }
                        if (borderless) {
                            writeLines(out, oc); writeLines(out, om); writeLines(out, oy);
                        } else {
                            for (int z = 0; z < 3; z++) {
                                int ln = (st[g[z] + 3] & 0xff) | ((st[g[z] + 4] & 0xff) << 8);
                                out.write(st, g[z], 5 + ln);
                            }
                            writeLines(out, ok);
                        }
                        groups++;
                    }
                    k++;
                    continue;
                }
                if (planes == 4 && k % 4 != 0) {
                    // группа прервана другой командой - выписываем накопленное как есть
                    for (int z = 0; z < k % 4; z++) {
                        int ln = (st[g[z] + 3] & 0xff) | ((st[g[z] + 4] & 0xff) << 8);
                        out.write(st, g[z], 5 + ln);
                    }
                    k = 0;
                }
                if (borderless && cmd == 'p') {
                    byte[] pb = java.util.Arrays.copyOfRange(st, off + 5, off + 5 + len);
                    pb[22] = (byte) (outWidth >>> 24); pb[23] = (byte) (outWidth >>> 16); pb[24] = (byte) (outWidth >>> 8); pb[25] = (byte) outWidth;
                    writeCmd(out, 'p', pb);
                } else if (borderless && cmd == 't') {
                    writeCmd(out, 't', T_BL);
                } else if (borderless && cmd == 'L') {
                    k = 0;
                    writeCmd(out, 'L', new byte[]{'C', 'M', 'Y'});
                } else if (borderless && cmd == 'e' && len == 2 && (st[off + 5] & 0x80) != 0) {
                    writeCmd(out, 'e', new byte[]{0x00, 0x01});
                    eFix++;
                } else {
                    if (cmd == 'L') k = 0;
                    out.write(st, off, 5 + len);
                }
            }
            if (planes == 4 && k % 4 != 0) {
                for (int z = 0; z < k % 4; z++) {
                    int ln = (st[g[z] + 3] & 0xff) | ((st[g[z] + 4] & 0xff) << 8);
                    out.write(st, g[z], 5 + ln);
                }
            }
            out.write(st, tail, st.length - tail);
            if (borderless) c.note("без полей: групп строк " + groups + ", K перенесён в CMY (точек K " + kInk + "), ширина " + pWidth + " -> " + outWidth
                    + ", подача исправлена " + eFix + ", L=CMY, t как у драйвера");
            else c.note("K-плоскость инвертирована построчно, групп " + groups);
            return out.toByteArray();
        } catch (Throwable e) {
            c.note("растр: ошибка обработки " + e);
            return st;
        }
    }

    private static void writeCmd(ByteArrayOutputStream out, char cmd, byte[] body) {
        out.write(0x1b); out.write(0x28); out.write(cmd);
        out.write(body.length & 0xff); out.write((body.length >> 8) & 0xff);
        out.write(body, 0, body.length);
    }

    private static byte[] hex(String h) {
        String[] p = h.trim().split("\\s+");
        byte[] r = new byte[p.length];
        for (int i = 0; i < p.length; i++) r[i] = (byte) Integer.parseInt(p[i], 16);
        return r;
    }

    /**
     * Подгоняет заголовок растра Gutenprint под то, что шлёт драйвер Canon для режима "только чёрный":
     * качество 1 = черновик (300 dpi), 2 = стандарт, 3 = высокое (600 dpi). Значения взяты из захватов драйвера.
     */
    private static byte[] patchRasterHeader(byte[] st, int q, boolean mono, boolean photo, CanonIvec c) {
        final byte[] T_STD = hex("80 00 01 00 00 00 00 00 00 00 00 00 01 00 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00");
        final byte[] T_HIGH = hex("80 80 01 00 00 00 00 00 00 00 00 00 02 00 03 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00");
        final byte[] T_C_DRAFT = hex("80 00 01 01 00 02 01 00 02 01 00 02 01 00 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00");
        final byte[] T_C_STD = hex("80 80 01 02 00 03 02 00 03 01 00 02 01 00 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00");
        final byte[] T_C_HIGH = hex("80 80 01 02 00 04 02 00 04 02 00 03 02 00 03 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00");
        final byte[] T_PHOTO_HIGH = hex("80 80 01 02 00 04 02 00 04 02 00 04 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00");
        final byte[] P_PHOTO = hex("00 03 00 16 01 00 01 00");
        final byte[] P_C_STD = hex("00 03 00 00 02 00 01 00");
        final byte[] P_WIN = hex("00 03 00 00 01 00 01 00");
        // без полей (захват драйвера: монохром без полей = цвет CMY, стандарт)
        final byte[] T_BL = hex("80 80 01 02 00 03 02 00 03 01 00 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00");
        try {
            int start = -1;
            for (int i = 0; i + 7 < Math.min(st.length, 400); i++) {
                if ((st[i] & 0xff) == 0x1b && st[i + 1] == 0x5b && st[i + 2] == 0x4b && st[i + 3] == 0x02 && st[i + 4] == 0x00
                        && st[i + 5] == 0x00 && st[i + 6] == 0x0f) start = i + 7;
            }
            if (start < 0) { c.note("заголовок растра не найден, не меняю"); return st; }
            boolean cmy3 = false;
            for (int i = start; i + 8 < st.length && i < start + 4096; i++) {
                if ((st[i] & 0xff) == 0x1b && st[i + 1] == 0x28 && st[i + 2] == 0x4c && st[i + 3] == 0x03
                        && st[i + 5] == 'C' && st[i + 6] == 'M' && st[i + 7] == 'Y') { cmy3 = true; break; }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(st, 0, start);
            int o = start;
            while (o + 5 <= st.length && (st[o] & 0xff) == 0x1b && st[o + 1] == 0x28) {
                char cmd = (char) (st[o + 2] & 0xff);
                if (cmd == 'F') break;
                int len = (st[o + 3] & 0xff) | ((st[o + 4] & 0xff) << 8);
                byte[] body = new byte[len];
                System.arraycopy(st, o + 5, body, 0, len);
                if (borderless) {
                    if (cmd == 'c') body = new byte[]{0x30, (byte) (photo ? 0x05 : 0x00), 0x02};
                    else if (cmd == 't') body = cmy3 ? T_BL : T_C_STD;
                    else if (cmd == 'P') { body = (photo ? P_PHOTO : P_WIN).clone(); body[4] = 0x02; }
                    else if (cmd == 'l' && photo) body = new byte[]{0x34, 0x05, 0x00};
                    out.write(0x1b); out.write(0x28); out.write(cmd);
                    out.write(body.length & 0xff); out.write((body.length >> 8) & 0xff);
                    out.write(body, 0, body.length);
                    o += 5 + len;
                    continue;
                }
                if (cmd == 'c') body = new byte[]{(byte) (mono ? 0x31 : 0x30), (byte) (photo ? 0x05 : 0x00), (byte) q};
                else if (cmd == 't' && !photo) body = mono ? ((q == 3) ? T_HIGH : T_STD) : (q == 1 ? T_C_DRAFT : (q == 3 ? T_C_HIGH : T_C_STD));
                else if (cmd == 't' && photo && q == 3) body = T_PHOTO_HIGH;
                // ESC(e - это подача бумаги (пропуск пустых строк сверху), её не трогаем: от неё зависит верхнее поле
                else if (cmd == 'l' && photo) body = new byte[]{0x34, 0x05, 0x00};
                else if (cmd == 'P' && !borderless) body = photo ? P_PHOTO : ((!mono && q == 2) ? P_C_STD : P_WIN);
                out.write(0x1b); out.write(0x28); out.write(cmd);
                out.write(body.length & 0xff); out.write((body.length >> 8) & 0xff);
                out.write(body, 0, body.length);
                o += 5 + len;
            }
            out.write(st, o, st.length - o);
            try {
                // диагностика полей: команды заголовка и число пустых строк до первого рисунка
                StringBuilder hd = new StringBuilder();
                int q2 = start;
                while (q2 + 5 <= o) {
                    int l2 = (st[q2 + 3] & 0xff) | ((st[q2 + 4] & 0xff) << 8);
                    char cc = (char) (st[q2 + 2] & 0xff);
                    if (cc == 'd' || cc == 'p' || cc == 'L' || cc == 'P') {
                        hd.append(cc).append('=');
                        for (int z = 0; z < l2; z++) hd.append(String.format(Locale.US, "%02x", st[q2 + 5 + z] & 0xff));
                        hd.append(' ');
                    }
                    q2 += 5 + l2;
                }
                int blank = 0, rowsN = 0, firstInk = -1, lastInk = -1;
                int r2 = o;
                while (r2 + 5 <= st.length && (st[r2] & 0xff) == 0x1b && st[r2 + 1] == 0x28 && st[r2 + 2] == 0x46) {
                    int l2 = (st[r2 + 3] & 0xff) | ((st[r2 + 4] & 0xff) << 8);
                    byte[] u = unpack(st, r2 + 5, l2);
                    boolean ink = false;
                    for (byte bb : u) if (bb != 0) { ink = true; break; }
                    if (ink) { if (firstInk < 0) firstInk = rowsN; lastInk = rowsN; }
                    rowsN++;
                    r2 += 5 + l2;
                }
                c.note("поля: " + hd + "| строк растра " + rowsN + ", первая с краской " + firstInk + ", последняя " + lastInk);
            } catch (Throwable ignored) { }
            c.note("заголовок растра подогнан под драйвер Canon: " + (mono ? "ч/б" : "цвет") + (photo ? ", фото" : "") + ", качество " + q);
            return out.toByteArray();
        } catch (Throwable t) {
            c.note("не удалось подогнать заголовок: " + t);
            return st;
        }
    }

    private static byte[] bjlText(String line) {
        byte[] body = ("BJLSTART\nControlMode=Common\n" + line + "\nBJLEND\n").getBytes(StandardCharsets.US_ASCII);
        byte[] r = new byte[7 + body.length];
        r[0] = 0x1b; r[1] = 0x5b; r[2] = 0x4b; r[3] = 0x02; r[4] = 0x00; r[5] = 0x00; r[6] = 0x1f;
        System.arraycopy(body, 0, r, 7, body.length);
        return r;
    }

    /** Диагностика без печати: спрашивает у принтера его возможности и показывает сырые ответы. */
    static String probe(String ip) {
        CanonIvec c = new CanonIvec(ip, DEFAULT_PORT, null);
        StringBuilder r = new StringBuilder();
        try {
            c.openSession();
            String id = nextJobId();
            String[] ops = {"GetCapability", "GetConfiguration", "GetSupportedConfiguration", "GetStatus"};
            for (String op : ops) {
                String xml = HDR + "<cmd " + NS + "><ivec:contents><ivec:operation>" + op + "</ivec:operation>"
                        + "<ivec:param_set servicetype=\"print\"><ivec:jobID>" + id + "</ivec:jobID>"
                        + "</ivec:param_set></ivec:contents></cmd>";
                r.append("=== ").append(op).append(" ===\n");
                c.command(xml);
                for (int i = 0; i < 6; i++) {
                    String x = c.poll();
                    if (!x.isEmpty()) r.append(x).append("\n");
                    sleep(150);
                }
            }
            c.close();
        } catch (Throwable t) {
            r.append("ERR: ").append(t.getMessage());
        } finally {
            c.closeSocket();
        }
        return r.toString();
    }

    // ---------------- XML-команды (дословно как у Canon PRINT) ----------------

    private static String startJob(String id) {
        return HDR + "<cmd " + NS + "><ivec:contents><ivec:operation>StartJob</ivec:operation>"
                + "<ivec:param_set servicetype=\"print\"><ivec:jobID>" + id + "</ivec:jobID>"
                + "<ivec:bidi>1</ivec:bidi></ivec:param_set></ivec:contents></cmd>";
    }

    private static String endJob(String id) {
        return HDR + "<cmd " + NS + "><ivec:contents><ivec:operation>EndJob</ivec:operation>"
                + "<ivec:param_set servicetype=\"print\"><ivec:jobID>" + id + "</ivec:jobID>"
                + "</ivec:param_set></ivec:contents></cmd>";
    }

    private static String modeShift(String id) {
        return HDR + "<cmd " + NS + NS_VCN + "><ivec:contents><ivec:operation>VendorCmd</ivec:operation>"
                + "<ivec:param_set servicetype=\"print\"><ivec:jobID>" + id + "</ivec:jobID>"
                + "<vcn:ijoperation>ModeShift</vcn:ijoperation><vcn:ijmode>1</vcn:ijmode>"
                + "</ivec:param_set></ivec:contents></cmd>";
    }

    /** Растр уже полностью готов (без полей: строится в BorderlessRaster) - заголовок не трогать. */
    static volatile boolean rasterReady = false;

    /** Заменяет в потоке Gutenprint заголовок и строки растра на готовые (body), оставляя обёртку BJL и хвост. */
    static byte[] spliceRaster(byte[] st, byte[] body) {
        int bj = -1;
        for (int i = 0; i + 6 <= st.length; i++) {
            if (st[i] == 'B' && st[i + 1] == 'J' && st[i + 2] == 'L' && st[i + 3] == 'E' && st[i + 4] == 'N' && st[i + 5] == 'D') { bj = i; break; }
        }
        int start = -1;
        for (int i = Math.max(0, bj); i + 1 < st.length; i++) {
            if ((st[i] & 0xff) == 0x1b && st[i + 1] == 0x28) { start = i; break; }
        }
        if (bj < 0 || start < 0) return null;
        int o = start;
        while (o + 5 <= st.length && (st[o] & 0xff) == 0x1b && st[o + 1] == 0x28) {
            int len = (st[o + 3] & 0xff) | ((st[o + 4] & 0xff) << 8);
            if (o + 5 + len > st.length) break;
            o += 5 + len;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(start + body.length + (st.length - o));
        out.write(st, 0, start);
        out.write(body, 0, body.length);
        out.write(st, o, st.length - o);
        return out.toByteArray();
    }

    /** Печать без полей (только JPEG-путь): задаётся перед печатью из MainActivity. */
    static volatile boolean borderless = false;

    private static String setConfiguration(String id, String paperSize, String paperType) {
        return HDR + "<cmd " + NS + "><ivec:contents><ivec:operation>SetConfiguration</ivec:operation>"
                + "<ivec:param_set servicetype=\"print\"><ivec:jobID>" + id + "</ivec:jobID>"
                + "<ivec:papersize>" + paperSize + "</ivec:papersize>"
                + "<ivec:papertype>" + paperType + "</ivec:papertype>"
                + "<ivec:borderlessprint>" + (borderless ? "ON" : "OFF") + "</ivec:borderlessprint></ivec:param_set></ivec:contents></cmd>";
    }

    private static String sendData(String id, int size) {
        return HDR + "<cmd " + NS + "><ivec:contents><ivec:operation>SendData</ivec:operation>"
                + "<ivec:param_set servicetype=\"print\"><ivec:jobID>" + id + "</ivec:jobID>"
                + "<ivec:format>JPEG</ivec:format><ivec:datasize>" + size + "</ivec:datasize>"
                + "</ivec:param_set></ivec:contents></cmd>";
    }

    private static byte[] bjlSetTime() {
        String t = new SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(new Date());
        byte[] body = ("BJLSTART\nControlMode=Common\nSetTime=" + t + "\nBJLEND\n").getBytes(StandardCharsets.US_ASCII);
        byte[] r = new byte[7 + body.length];
        r[0] = 0x1b; r[1] = 0x5b; r[2] = 0x4b; r[3] = 0x02; r[4] = 0x00; r[5] = 0x00; r[6] = 0x1f;
        System.arraycopy(body, 0, r, 7, body.length);
        return r;
    }

    // ---------------- BJNP ----------------

    private static byte[] header(int cmd, int seq, int session, int len) {
        byte[] h = new byte[16];
        h[0] = 'B'; h[1] = 'J'; h[2] = 'N'; h[3] = 'P';
        h[4] = 0x01;
        h[5] = (byte) cmd;
        h[6] = (byte) (seq >>> 24); h[7] = (byte) (seq >>> 16); h[8] = (byte) (seq >>> 8); h[9] = (byte) seq;
        h[10] = (byte) (session >>> 8); h[11] = (byte) session;
        h[12] = (byte) (len >>> 24); h[13] = (byte) (len >>> 16); h[14] = (byte) (len >>> 8); h[15] = (byte) len;
        return h;
    }

    private static void putUtf16(byte[] dst, int off, int max, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_16BE);
        System.arraycopy(b, 0, dst, off, Math.min(b.length, max - 2));
    }

    /** UDP JOB_DETAILS: формат из перехвата (8 нулей + три строки UTF-16BE). */
    private int jobDetails() throws IOException {
        byte[] pay = new byte[392];
        putUtf16(pay, 8, 64, "android ");
        putUtf16(pay, 72, 64, "android user");
        putUtf16(pay, 136, 256, "android document");
        byte[] pkt = new byte[16 + pay.length];
        System.arraycopy(header(0x10, 2, 0, pay.length), 0, pkt, 0, 16);
        System.arraycopy(pay, 0, pkt, 16, pay.length);
        try (DatagramSocket us = new DatagramSocket()) {
            us.setSoTimeout(2000);
            InetAddress addr = InetAddress.getByName(ip);
            for (int attempt = 0; attempt < 3; attempt++) {
                us.send(new DatagramPacket(pkt, pkt.length, addr, port));
                byte[] buf = new byte[256];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                try {
                    us.receive(resp);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }
                if (resp.getLength() >= 16 && buf[0] == 'B' && (buf[4] & 0xff) == 0x81 && (buf[5] & 0xff) == 0x10) {
                    return ((buf[10] & 0xff) << 8) | (buf[11] & 0xff);
                }
            }
        }
        throw new IOException("Принтер " + ip + " не ответил на запрос задания (UDP " + port
                + "). Проверьте IP и что телефон в той же Wi-Fi сети.");
    }

    private void connect() throws IOException {
        sock = new Socket();
        sock.setTcpNoDelay(true);
        try { sock.setSendBufferSize(262144); } catch (Exception ignored) { }
        sock.connect(new InetSocketAddress(ip, port), 8000);
        sock.setSoTimeout(20000);
        in = sock.getInputStream();
        out = sock.getOutputStream();
    }

    private byte[] readFully(int n) throws IOException {
        byte[] b = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(b, got, n - got);
            if (r < 0) throw new IOException("Принтер закрыл соединение");
            got += r;
        }
        return b;
    }

    /** Один обмен: кадр -> ответ. Возвращает payload ответа. */
    private byte[] exchange(int cmd, byte[] payload) throws IOException {
        byte[] frame = new byte[16 + payload.length];
        System.arraycopy(header(cmd, seq++, session, payload.length), 0, frame, 0, 16);
        System.arraycopy(payload, 0, frame, 16, payload.length);
        out.write(frame);
        out.flush();
        byte[] rh = readFully(16);
        if (rh[0] != 'B' || rh[1] != 'J' || rh[2] != 'N' || rh[3] != 'P') {
            throw new IOException("Неверный ответ принтера (не BJNP)");
        }
        int len = ((rh[12] & 0xff) << 24) | ((rh[13] & 0xff) << 16) | ((rh[14] & 0xff) << 8) | (rh[15] & 0xff);
        if (len < 0 || len > (1 << 20)) throw new IOException("Неверная длина ответа принтера: " + len);
        byte[] rp = len > 0 ? readFully(len) : new byte[0];
        if ((rh[4] & 0xff) != 0x81 || (rh[5] & 0xff) != cmd) {
            throw new IOException(String.format(Locale.US, "Неожиданный ответ принтера: %02x %02x (ждали 81 %02x)",
                    rh[4] & 0xff, rh[5] & 0xff, cmd));
        }
        return rp;
    }

    /**
     * Отправка небольшого блока (XML-команда, BJL). Если буфер принтера ещё занят данными страницы,
     * он отвечает "принято 0" - тогда ждём и повторяем, пока не примет всё. Раньше такой EndJob
     * просто терялся: принтер допечатывал лист, но задание не закрывалось ("Принтер в работе..." до отмены).
     */
    private void sendRaw(byte[] data) throws IOException {
        int pos = 0, zeros = 0;
        long t0 = System.currentTimeMillis();
        while (pos < data.length) {
            checkCancel();
            byte[] part = pos == 0 ? data : java.util.Arrays.copyOfRange(data, pos, data.length);
            byte[] ack = exchange(0x21, part);
            int v = part.length;
            if (ack.length == 4) {
                v = ((ack[0] & 0xff) << 24) | ((ack[1] & 0xff) << 16) | ((ack[2] & 0xff) << 8) | (ack[3] & 0xff);
            }
            if (v <= 0) {
                if (zeros++ == 0) note("принтер занят, команда (" + part.length + " байт) ждёт места в буфере");
                if (System.currentTimeMillis() - t0 > 600000) throw new IOException("принтер 10 минут не принимает команду");
                try { poll(); } catch (IOException ignored) { }
                try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("прервано"); }
                continue;
            }
            pos += Math.min(v, part.length);
        }
        if (zeros > 0) note("команда принята после ожидания " + (System.currentTimeMillis() - t0) / 1000 + " с");
    }

    private void command(String xml) throws IOException {
        sendRaw(xml.getBytes(StandardCharsets.UTF_8));
    }

    private void checkAck(byte[] ack, int sent) {
        if (ack.length == 4) {
            int v = ((ack[0] & 0xff) << 24) | ((ack[1] & 0xff) << 16) | ((ack[2] & 0xff) << 8) | (ack[3] & 0xff);
            if (v != sent) note("принято " + v + " из " + sent + " байт");
        }
    }

    private void sendData(byte[] data) throws IOException {
        final int chunk = 4096;
        int pos = 0;
        int lastPct = -1;
        while (pos < data.length) {
            checkCancel();
            int n = Math.min(chunk, data.length - pos);
            byte[] part = new byte[n];
            System.arraycopy(data, pos, part, 0, n);
            checkAck(exchange(0x21, part), n);
            pos += n;
            int pct = (int) ((long) pos * 100 / data.length);
            if (pct / 10 != lastPct / 10) {
                lastPct = pct;
                say("Отправка на принтер: " + pct + "%");
            }
        }
    }

    private String poll() throws IOException {
        byte[] rp = exchange(0x20, new byte[0]);
        if (rp.length == 0) return "";
        String r = new String(rp, StandardCharsets.UTF_8);
        trackStatus(r);
        return r;
    }

    /** Читает ответы принтера, пока не придёт <op>Response; NG -> ошибка. */
    private void waitFor(String op, long timeoutMs, long sleepMs) throws IOException {
        String tag = "<ivec:operation>" + op + "Response</ivec:operation>";
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            checkCancel();
            String r = poll();
            if (r.contains(tag)) {
                String resp = field(r, "ivec:response");
                if ("OK".equals(resp)) return;
                String detail = field(r, "ivec:response_detail");
                throw new IOException(op + ": принтер ответил " + resp + (detail.isEmpty() ? "" : " (" + detail + ")"));
            }
            sleep(sleepMs);
        }
        throw new IOException("Таймаут ожидания ответа на " + op
                + (lastStatus.isEmpty() ? "" : ". Статус принтера: " + lastStatus
                + (lastDetail.isEmpty() ? "" : " / " + lastDetail)));
    }

    private void trackStatus(String r) {
        if (r.contains("GetStatusResponse")) {
            String s = field(r, "ivec:status");
            if (!s.isEmpty()) lastStatus = s;
            lastDetail = field(r, "ivec:status_detail");
            Matcher m = Pattern.compile("CIR:([^;<]*)").matcher(r);
            if (m.find()) lastInk = m.group(1);
            if (!lastDetail.isEmpty()) say("Принтер: " + lastStatus + " / " + lastDetail);
        }
    }

    private static String field(String xml, String tag) {
        Matcher m = Pattern.compile("<" + Pattern.quote(tag) + ">([^<]*)</" + Pattern.quote(tag) + ">").matcher(xml);
        return m.find() ? m.group(1).trim() : "";
    }

    private void close() {
        try {
            byte[] pkt = header(0x11, seq, session, 0);
            try (DatagramSocket us = new DatagramSocket()) {
                us.setSoTimeout(1500);
                us.send(new DatagramPacket(pkt, pkt.length, InetAddress.getByName(ip), port));
                byte[] buf = new byte[64];
                us.receive(new DatagramPacket(buf, buf.length));
            }
        } catch (Throwable ignored) {
        }
    }

    /** Открывает сессию; если принтер ещё освобождает прошлое задание (ECONNREFUSED) - ждёт и повторяет. */
    private void openSession() throws IOException {
        IOException last = null;
        for (int i = 0; i < 45; i++) {
            checkCancel();
            try {
                session = jobDetails();
                connect();
                exchange(0x14, new byte[]{0, 0, 0, 0x50});
                return;
            } catch (IOException e) {
                last = e;
                closeSocket();
                seq = 3;
                if (i == 0) say("Принтер занят, жду...");
                try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw new IOException("прервано"); }
            }
        }
        throw last;
    }

    private void closeSocket() {
        try { if (sock != null) sock.close(); } catch (IOException ignored) { }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void say(String s) {
        if (progress != null) progress.update(s);
    }

    private void note(String s) {
        notes.append("\n").append(s);
    }

    private String summary() {
        StringBuilder b = new StringBuilder();
        if (!lastStatus.isEmpty()) b.append("\nСтатус принтера: ").append(lastStatus);
        if (!lastDetail.isEmpty()) b.append(" / ").append(lastDetail);
        if (!lastInk.isEmpty()) b.append("\nЧернила (CIR): ").append(lastInk);
        b.append(notes);
        return b.toString();
    }
}
