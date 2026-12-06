// Menyisipkan garis kontur ke peta Mapsforge v3 yang sudah jadi (tanpa generate ulang).
// Input kontur: file teks, satu garis per baris: "<ketinggian> lat,lon lat,lon ..."
// Tag yang ditambahkan (standar peta Mapsforge/OpenAndroMaps):
//   contour_ext=elevation_major (tiap 100 m), _medium (tiap 50 m), _minor (lainnya)
// Pemakaian: java ContourInject peta_masuk.map kontur.txt peta_keluar.map

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class ContourInject {

    static final String[] TAG_BARU = {"contour_ext=elevation_major", "contour_ext=elevation_medium", "contour_ext=elevation_minor"};
    static final int[] ZOOM_MUNCUL = {12, 13, 14};   // major tampil dari zoom 12, medium 13, minor 14

    static class Garis { int ele; double[] c; }   // c = lat,lon,lat,lon,...

    static List<Garis> bacaKontur(Path p) throws IOException {
        List<Garis> r = new ArrayList<>();
        for (String line : Files.readAllLines(p)) {
            String[] s = line.trim().split("\\s+");
            if (s.length < 3) continue;
            Garis g = new Garis(); g.ele = Integer.parseInt(s[0]); g.c = new double[(s.length - 1) * 2];
            for (int i = 1; i < s.length; i++) {
                String[] ll = s[i].split(",");
                g.c[(i - 1) * 2] = Double.parseDouble(ll[0]); g.c[(i - 1) * 2 + 1] = Double.parseDouble(ll[1]);
            }
            r.add(g);
        }
        return r;
    }

    static int kelas(int ele) { return ele % 100 == 0 ? 0 : ele % 50 == 0 ? 1 : 2; }

    // ---------- tulis angka VBE ----------
    static void vu(ByteArrayOutputStream o, long v) { while (v >= 0x80) { o.write((int) (v & 0x7f) | 0x80); v >>>= 7; } o.write((int) v); }
    static void vs(ByteArrayOutputStream o, long v) {
        boolean neg = v < 0; long a = Math.abs(v);
        while (a >= 0x40) { o.write((int) (a & 0x7f) | 0x80); a >>>= 7; }
        o.write((int) a | (neg ? 0x40 : 0));
    }
    static void str(ByteArrayOutputStream o, String s) { byte[] b = s.getBytes(StandardCharsets.UTF_8); vu(o, b.length); o.write(b, 0, b.length); }

    /** Potong garis ke batas tile (dengan sedikit tambahan), hasil: beberapa potongan. */
    static List<double[]> potong(double[] c, double n, double s, double w, double e) {
        double m = 0.0005; n += m; s -= m; w -= m; e += m;
        List<double[]> hasil = new ArrayList<>(); List<Double> cur = new ArrayList<>();
        int np = c.length / 2;
        for (int i = 0; i < np; i++) {
            double la = c[i * 2], lo = c[i * 2 + 1];
            boolean dalam = la <= n && la >= s && lo >= w && lo <= e;
            boolean segDalam = dalam;
            if (!dalam && i + 1 < np) { double la2 = c[i * 2 + 2], lo2 = c[i * 2 + 3]; segDalam = la2 <= n && la2 >= s && lo2 >= w && lo2 <= e; }
            boolean prevDalam = false;
            if (i > 0) { double la0 = c[i * 2 - 2], lo0 = c[i * 2 - 1]; prevDalam = la0 <= n && la0 >= s && lo0 >= w && lo0 <= e; }
            if (dalam || segDalam || prevDalam) { cur.add(la); cur.add(lo); }
            else if (!cur.isEmpty()) { if (cur.size() >= 4) hasil.add(toArr(cur)); cur.clear(); }
        }
        if (cur.size() >= 4) hasil.add(toArr(cur));
        return hasil;
    }
    static double[] toArr(List<Double> l) { double[] a = new double[l.size()]; for (int i = 0; i < a.length; i++) a[i] = l.get(i); return a; }

    /** Satu catatan way Mapsforge (tanpa debug signature). */
    static byte[] wayRecord(int tagId, int ele, double[] c, int la0, int lo0) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0xFF); body.write(0xFF);           // sub-tile bitmap: semua
        body.write((5 << 4) | 1);                     // layer 0, 1 tag
        vu(body, tagId);
        body.write(0x80);                             // flag: ada nama (ketinggian)
        str(body, String.valueOf(ele));
        vu(body, 1);                                  // 1 blok koordinat
        int np = c.length / 2;
        vu(body, np);
        int pla = 0, plo = 0;
        for (int i = 0; i < np; i++) {
            int la = (int) Math.round(c[i * 2] * 1e6), lo = (int) Math.round(c[i * 2 + 1] * 1e6);
            if (i == 0) { vs(body, la - la0); vs(body, lo - lo0); }
            else { vs(body, la - pla); vs(body, lo - plo); }
            pla = la; plo = lo;
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = body.toByteArray();
        vu(o, b.length); o.write(b, 0, b.length);
        return o.toByteArray();
    }

    public static void main(String[] a) throws Exception {
        Path in = Paths.get(a[0]), kontur = Paths.get(a[1]), out = Paths.get(a[2]);
        List<Garis> garis = bacaKontur(kontur);
        byte[] h = new byte[65536];
        try (InputStream i = Files.newInputStream(in)) { i.readNBytes(h, 0, h.length); }
        TagOrderFix.Info H = TagOrderFix.baca(h);
        if (H.debug) throw new IOException("peta debug tidak didukung");
        for (String t : H.way) for (String b : TAG_BARU) if (t.equals(b)) throw new IOException("peta sudah berisi kontur");
        int hEnd = H.wayListEnd + 1 + 19;
        if (H.subStart != hEnd) throw new IOException("sub-file tidak tepat setelah header");
        int idBase = H.way.length;

        // tile mana saja yang terkena
        int bz = H.baseZoom;
        int L = MapPreview.lonToTileX(H.minLon / 1e6, bz), R = MapPreview.lonToTileX(H.maxLon / 1e6, bz);
        int T = MapPreview.latToTileY(H.maxLat / 1e6, bz), B = MapPreview.latToTileY(H.minLat / 1e6, bz);
        int W = R - L + 1; long n = (long) W * (B - T + 1);
        Map<Long, List<byte[]>[]> tambahan = new TreeMap<>();   // indeks tile -> per kelas
        int potongan = 0;
        for (Garis g : garis) {
            double mnLa = 90, mxLa = -90, mnLo = 180, mxLo = -180;
            for (int i = 0; i < g.c.length; i += 2) { mnLa = Math.min(mnLa, g.c[i]); mxLa = Math.max(mxLa, g.c[i]); mnLo = Math.min(mnLo, g.c[i + 1]); mxLo = Math.max(mxLo, g.c[i + 1]); }
            for (int ty = MapPreview.latToTileY(mxLa, bz); ty <= MapPreview.latToTileY(mnLa, bz); ty++)
                for (int tx = MapPreview.lonToTileX(mnLo, bz); tx <= MapPreview.lonToTileX(mxLo, bz); tx++) {
                    if (tx < L || tx > R || ty < T || ty > B) continue;
                    double tn = MapPreview.tileYToLat(ty, bz), ts = MapPreview.tileYToLat(ty + 1, bz);
                    double tw = MapPreview.tileXToLon(tx, bz), te = MapPreview.tileXToLon(tx + 1, bz);
                    int la0 = (int) Math.round(tn * 1e6), lo0 = (int) Math.round(tw * 1e6);
                    for (double[] pc : potong(g.c, tn, ts, tw, te)) {
                        long idx = (long) (ty - T) * W + (tx - L);
                        @SuppressWarnings("unchecked") List<byte[]>[] per = tambahan.computeIfAbsent(idx, k -> new List[]{new ArrayList<>(), new ArrayList<>(), new ArrayList<>()});
                        int k = kelas(g.ele);
                        per[k].add(wayRecord(idBase + k, g.ele, pc, la0, lo0));
                        potongan++;
                    }
                }
        }
        System.out.println(garis.size() + " garis kontur -> " + potongan + " potongan di " + tambahan.size() + " tile");

        // header baru
        String[] wayBaru = Arrays.copyOf(H.way, H.way.length + TAG_BARU.length);
        System.arraycopy(TAG_BARU, 0, wayBaru, H.way.length, TAG_BARU.length);
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        hdr.write(h, 0, H.wayListStart - 2);
        hdr.write(wayBaru.length >> 8); hdr.write(wayBaru.length); hdr.write(TagOrderFix.daftar(wayBaru));
        hdr.write(h, H.wayListEnd, hEnd - H.wayListEnd);
        byte[] nh = hdr.toByteArray();

        int rows = H.maxZoom - H.minZoom + 1;
        try (RandomAccessFile raf = new RandomAccessFile(in.toFile(), "r")) {
            byte[] index = new byte[(int) (n * 5)];
            raf.seek(H.subStart); raf.readFully(index);
            long[] off = new long[(int) n + 1]; boolean[] air = new boolean[(int) n];
            for (int t = 0; t < n; t++) { long v = MapPreview.MapFile.five(index, t * 5); off[t] = v & 0x7FFFFFFFFFL; air[t] = (v & 0x8000000000L) != 0; }
            off[(int) n] = H.subSize;
            if (off[0] != n * 5) throw new IOException("susunan index tak terduga");

            Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
            try (RandomAccessFile o = new RandomAccessFile(tmp.toFile(), "rw")) {
                o.setLength(0);
                o.write(nh);
                long subStart = nh.length;
                o.write(new byte[(int) (n * 5)]);   // index diisi belakangan
                long pos = n * 5;
                byte[] newIndex = new byte[(int) (n * 5)];
                for (int t = 0; t < n; t++) {
                    int len = (int) (off[t + 1] - off[t]);
                    byte[] d = new byte[len];
                    raf.seek(H.subStart + off[t]); raf.readFully(d);
                    List<byte[]>[] per = tambahan.get((long) t);
                    if (per != null) d = sisipkan(d, rows, H.minZoom, per);
                    long v = pos | (air[t] && per == null ? 0x8000000000L : 0);
                    for (int k = 0; k < 5; k++) newIndex[t * 5 + k] = (byte) (v >>> (8 * (4 - k)));
                    o.write(d); pos += d.length;
                }
                long fileSize = subStart + pos;
                o.seek(subStart); o.write(newIndex);
                ByteBuffer bb = ByteBuffer.wrap(nh);
                bb.putInt(20, nh.length - 24);
                bb.putLong(28, fileSize);
                bb.putLong(nh.length - 16, subStart);   // alamat sub-file
                bb.putLong(nh.length - 8, pos);         // ukuran sub-file
                o.seek(0); o.write(nh);
            }
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
        }
        System.out.println("Selesai: " + out + " (" + Files.size(out) + " byte)");
    }

    /** Sisipkan way baru ke satu tile: tabel zoom diperbarui, way ditempatkan sesuai urutan zoom. */
    static byte[] sisipkan(byte[] d, int rows, int minZoom, List<byte[]>[] per) throws IOException {
        MapPreview.Buf b = new MapPreview.Buf(d, 0, d.length);
        int[] p = new int[rows], w = new int[rows];
        for (int r = 0; r < rows; r++) { p[r] = b.vu(); w[r] = b.vu(); }
        int first = b.vu(); int after = b.pos;
        byte[] poiBytes = Arrays.copyOfRange(d, after, after + first);
        // pisahkan catatan way per baris zoom
        List<List<byte[]>> wayPerRow = new ArrayList<>();
        b.pos = after + first;
        for (int r = 0; r < rows; r++) {
            List<byte[]> l = new ArrayList<>();
            for (int i = 0; i < w[r]; i++) {
                int st = b.pos; int size = b.vu(); int end = b.pos + size;
                l.add(Arrays.copyOfRange(d, st, end)); b.pos = end;
            }
            wayPerRow.add(l);
        }
        if (b.pos != d.length) throw new IOException("sisa data tak terduga di tile");
        for (int k = 0; k < per.length; k++) {
            int r = Math.max(0, Math.min(rows - 1, ZOOM_MUNCUL[k] - minZoom));
            wayPerRow.get(r).addAll(per[k]); w[r] += per[k].size();
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int r = 0; r < rows; r++) { vu(o, p[r]); vu(o, w[r]); }
        vu(o, poiBytes.length);
        o.write(poiBytes, 0, poiBytes.length);
        for (List<byte[]> l : wayPerRow) for (byte[] x : l) o.write(x, 0, x.length);
        return o.toByteArray();
    }
}
