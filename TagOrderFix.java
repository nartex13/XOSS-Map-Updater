// Menyamakan urutan daftar tag di peta hasil dengan peta asli XOSS.
// mapsforge-writer mengurutkan tag berdasarkan frekuensi, jadi urutannya bisa beda dengan peta asli.
// Spesifikasi Mapsforge membolehkan itu, tapi firmware XOSS kemungkinan memakai nomor urut tag secara langsung.
// Perbaikan dilakukan di tempat: nomor tag (1 byte, < 128) di setiap POI/jalan diganti, ukuran file tidak berubah.

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class TagOrderFix {

    static class Info {
        String[] poi, way; int poiListStart, poiListEnd, wayListStart, wayListEnd;
        boolean debug; int baseZoom, minZoom, maxZoom; long subStart, subSize;
        int minLat, minLon, maxLat, maxLon;
    }

    static Info baca(byte[] h) throws IOException {
        Info in = new Info();
        MapPreview.Buf b = new MapPreview.Buf(h, 0, h.length);
        if (!new String(h, 0, 20, StandardCharsets.US_ASCII).equals("mapsforge binary OSM")) throw new IOException("bukan file Mapsforge");
        b.pos = 20; b.int32(); int ver = b.int32(); b.int64(); b.int64();
        if (ver != 3) throw new IOException("versi " + ver + " belum didukung");
        in.minLat = b.int32(); in.minLon = b.int32(); in.maxLat = b.int32(); in.maxLon = b.int32();
        b.int16(); b.str(); int fl = b.u8(); in.debug = (fl & 0x80) != 0;
        if ((fl & 0x40) != 0) b.int64();
        if ((fl & 0x20) != 0) b.u8();
        if ((fl & 0x10) != 0) b.str();
        if ((fl & 0x08) != 0) b.str();
        if ((fl & 0x04) != 0) b.str();
        in.poi = new String[b.int16()]; in.poiListStart = b.pos;
        for (int i = 0; i < in.poi.length; i++) in.poi[i] = b.str();
        in.poiListEnd = b.pos;
        in.way = new String[b.int16()]; in.wayListStart = b.pos;
        for (int i = 0; i < in.way.length; i++) in.way[i] = b.str();
        in.wayListEnd = b.pos;
        int nz = b.u8();
        if (nz != 1) throw new IOException("peta dengan " + nz + " zoom interval belum didukung");
        in.baseZoom = b.u8(); in.minZoom = b.u8(); in.maxZoom = b.u8(); in.subStart = b.int64(); in.subSize = b.int64();
        return in;
    }

    static byte[] daftar(String[] tags) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (String t : tags) {
            byte[] s = t.getBytes(StandardCharsets.UTF_8); int n = s.length;
            while (n >= 0x80) { o.write((n & 0x7f) | 0x80); n >>>= 7; }
            o.write(n); o.write(s, 0, s.length);
        }
        return o.toByteArray();
    }

    /** Hasil: null kalau berhasil; teks alasan kalau dilewati. File hasil ditulis ulang (via file sementara). */
    static String perbaiki(Path asli, Path hasil) throws IOException {
        byte[] ha = new byte[65536], hh = new byte[65536];
        try (InputStream i = Files.newInputStream(asli)) { i.readNBytes(ha, 0, ha.length); }
        try (InputStream i = Files.newInputStream(hasil)) { i.readNBytes(hh, 0, hh.length); }
        Info A = baca(ha), H = baca(hh);
        int hEnd = H.wayListEnd + 1 + 19;   // jumlah zoom interval (1) + satu interval (19)
        if (Arrays.equals(A.poi, H.poi) && Arrays.equals(A.way, H.way)) return "sudah sama dengan peta asli";
        List<String> lp = Arrays.asList(A.poi), lw = Arrays.asList(A.way);
        if (!lp.containsAll(Arrays.asList(H.poi)) || !lw.containsAll(Arrays.asList(H.way)))
            return "ada tag yang tidak ada di peta asli, urutan tidak disamakan";
        if (A.poi.length > 127 || A.way.length > 127) return "tag lebih dari 127, tidak didukung";
        int[] mapPoi = new int[H.poi.length], mapWay = new int[H.way.length];
        for (int i = 0; i < H.poi.length; i++) mapPoi[i] = lp.indexOf(H.poi[i]);
        for (int i = 0; i < H.way.length; i++) mapWay[i] = lw.indexOf(H.way[i]);

        // 1. header baru: daftar tag lengkap & berurutan seperti peta asli
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        hdr.write(hh, 0, H.poiListStart - 2);
        hdr.write(A.poi.length >> 8); hdr.write(A.poi.length); hdr.write(daftar(A.poi));
        hdr.write(A.way.length >> 8); hdr.write(A.way.length); hdr.write(daftar(A.way));
        hdr.write(hh, H.wayListEnd, hEnd - H.wayListEnd);
        byte[] nh = hdr.toByteArray();
        long geser = nh.length - hEnd;
        long subBaru = H.subStart + geser;
        long ukuranLama = Files.size(hasil), ukuranBaru = ukuranLama + geser;
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(nh);
        bb.putInt(20, nh.length - 24);            // ukuran header (setelah magic + field ini)
        bb.putLong(28, ukuranBaru);               // ukuran file
        bb.putLong(nh.length - 16, subBaru);      // alamat awal sub-file
        if (H.subStart != hEnd) throw new IOException("sub-file tidak tepat setelah header");

        Path tmp = hasil.resolveSibling(hasil.getFileName() + ".fix");
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(tmp));
             InputStream in = new BufferedInputStream(Files.newInputStream(hasil))) {
            o.write(nh);
            in.skipNBytes(H.subStart);
            in.transferTo(o);
        }
        // 2. ganti nomor tag di setiap tile (di tempat, ukuran tetap)
        long diubah;
        try (RandomAccessFile raf = new RandomAccessFile(tmp.toFile(), "rw")) {
            diubah = gantiNomor(raf, H, subBaru, mapPoi, mapWay);
        }
        Files.move(tmp, hasil, StandardCopyOption.REPLACE_EXISTING);
        System.out.println("  Urutan tag disamakan dengan peta asli (" + diubah + " tile diperbarui)");
        return null;
    }

    static long gantiNomor(RandomAccessFile raf, Info H, long subStart, int[] mapPoi, int[] mapWay) throws IOException {
        int L = MapPreview.lonToTileX(H.minLon / 1e6, H.baseZoom), R = MapPreview.lonToTileX(H.maxLon / 1e6, H.baseZoom);
        int T = MapPreview.latToTileY(H.maxLat / 1e6, H.baseZoom), B = MapPreview.latToTileY(H.minLat / 1e6, H.baseZoom);
        long n = (long) (R - L + 1) * (B - T + 1);
        byte[] index = new byte[(int) (n * 5)];
        raf.seek(subStart + (H.debug ? 16 : 0)); raf.readFully(index);
        int rows = H.maxZoom - H.minZoom + 1;
        long diubah = 0;
        for (long t = 0; t < n; t++) {
            long off = MapPreview.MapFile.five(index, (int) (t * 5)) & 0x7FFFFFFFFFL;
            long nx = t + 1 < n ? MapPreview.MapFile.five(index, (int) ((t + 1) * 5)) & 0x7FFFFFFFFFL : H.subSize;
            int len = (int) (nx - off);
            if (len <= 0) continue;
            byte[] d = new byte[len];
            raf.seek(subStart + off); raf.readFully(d);
            MapPreview.Buf b = new MapPreview.Buf(d, 0, len);
            if (H.debug) b.pos += 32;
            int pois = 0, ways = 0;
            for (int r = 0; r < rows; r++) { pois += b.vu(); ways += b.vu(); }
            int first = b.vu(); int after = b.pos;
            boolean ubah = false;
            for (int i = 0; i < pois; i++) {
                if (H.debug) b.pos += 32;
                b.vs(); b.vs(); int nt = b.u8() & 0x0F;
                for (int k = 0; k < nt; k++) { int id = d[b.pos]; if (id < 0 || id >= mapPoi.length) throw new IOException("tag POI tak dikenal di tile " + t); d[b.pos++] = (byte) mapPoi[id]; ubah = true; }
                int f = b.u8();
                if ((f & 0x80) != 0) b.str();
                if ((f & 0x40) != 0) b.str();
                if ((f & 0x20) != 0) b.vs();
            }
            b.pos = after + first;
            for (int i = 0; i < ways; i++) {
                if (H.debug) b.pos += 32;
                int size = b.vu(); int end = b.pos + size;
                b.pos += 2; int nt = b.u8() & 0x0F;
                for (int k = 0; k < nt; k++) { int id = d[b.pos]; if (id < 0 || id >= mapWay.length) throw new IOException("tag jalan tak dikenal di tile " + t); d[b.pos++] = (byte) mapWay[id]; ubah = true; }
                b.pos = end;
            }
            if (ubah) { raf.seek(subStart + off); raf.write(d); diubah++; }
        }
        return diubah;
    }

    // java TagOrderFix asli.map hasil.map   (hasil.map diubah di tempat)
    public static void main(String[] a) throws Exception {
        String r = perbaiki(Paths.get(a[0]), Paths.get(a[1]));
        System.out.println(r == null ? "Selesai" : "Dilewati: " + r);
    }
}
