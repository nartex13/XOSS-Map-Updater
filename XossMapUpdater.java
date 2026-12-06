// XOSS Map Updater - perbarui peta Mapsforge XOSS NAV/NAV Pro dari data OpenStreetMap terbaru.
// Dijalankan oleh "XOSS-Map-Updater.bat" (Java 17+, mode single-file: java XossMapUpdater.java).
//
// Alur:
//   1. Ambil semua *.map di folder peta_asli\
//   2. Backup ke backup\<tanggal-jam>\
//   3. Siapkan tools (Osmosis + mapsforge-map-writer) kalau belum ada
//   4. Siapkan data OSM (.osm.pbf), unduh ulang kalau sudah lebih tua dari MAX_UMUR_DATA_HARI
//   5. Untuk tiap peta: baca header (area, tag, zoom) -> buat tag-mapping -> generate ulang
//   6. Cek hasil, simpan ke hasil\

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.*;

public class XossMapUpdater {

    // ===== Pengaturan (boleh diubah) =====
    static String PBF_URL = "https://download.geofabrik.de/asia/indonesia-latest.osm.pbf";
    static int MAX_UMUR_DATA_HARI = 7;   // data OSM lokal diunduh ulang kalau lebih tua dari ini
    static String RAM = "6g";            // RAM untuk Java saat generate (turunkan ke 4g kalau PC 8GB)
    static String OSMOSIS_URL = "https://github.com/openstreetmap/osmosis/releases/download/0.49.2/osmosis-0.49.2.zip";
    static String WRITER_URL = "https://repo1.maven.org/maven2/org/mapsforge/mapsforge-map-writer/0.21.0/mapsforge-map-writer-0.21.0-jar-with-dependencies.jar";
    // =====================================

    static Path BASE, ASLI, HASIL, BACKUP, TOOLS, DATA, TMP;
    static int MIN_DISK_GB = 25;   // ruang kosong minimal untuk file sementara
    static boolean DRY = false;

    static volatile Process PROSES;   // Osmosis yang sedang jalan (untuk dihentikan saat batal)
    static volatile boolean SEDANG_JALAN = false;

    public static void main(String[] args) throws Exception {
        boolean cli = Arrays.asList(args).contains("--cli") || Arrays.asList(args).contains("--dry-run")
                || java.awt.GraphicsEnvironment.isHeadless();
        String[] sisa = Arrays.stream(args).filter(a -> !a.equals("--cli")).toArray(String[]::new);
        if (cli) {
            Runtime.getRuntime().addShutdownHook(new Thread(XossMapUpdater::hentikanProses));
            jalankan(sisa);
        } else {
            Gui.buka(sisa);
        }
    }

    static void hentikanProses() {
        Process p = PROSES;
        if (p != null && p.isAlive()) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
        try { Thread.sleep(1000); } catch (InterruptedException ignored) { }
        bersihkanTmp();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(Paths.get("hasil").toAbsolutePath(), "*.tmp")) {
            for (Path t : ds) Files.deleteIfExists(t);
        } catch (Exception ignored) { }
    }

    static void jalankan(String[] args) throws Exception {
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--dry-run": DRY = true; break;
                case "--pbf-url": PBF_URL = args[++i]; break;
                case "--max-umur": MAX_UMUR_DATA_HARI = Integer.parseInt(args[++i]); break;
                case "--ram": RAM = args[++i]; break;
                default: System.out.println("Opsi tidak dikenal: " + args[i]);
            }
        }
        BASE = Paths.get("").toAbsolutePath();
        ASLI = BASE.resolve("peta_asli"); HASIL = BASE.resolve("hasil");
        BACKUP = BASE.resolve("backup"); TOOLS = BASE.resolve("tools"); DATA = BASE.resolve("data");
        TMP = BASE.resolve("tmp");
        for (Path p : List.of(ASLI, HASIL, BACKUP, TOOLS, DATA, TMP)) Files.createDirectories(p);
        bersihkanTmp();

        judul("XOSS Map Updater");
        List<Path> maps = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(ASLI, "*.map")) { ds.forEach(maps::add); }
        Collections.sort(maps);
        if (maps.isEmpty()) {
            System.out.println("Belum ada file peta. Copy file .map dari XOSS ke folder:\n  " + ASLI);
            return;
        }

        // 1. Baca header semua peta dulu (kalau ada yang rusak, ketahuan sebelum unduh besar)
        judul("1. Membaca peta asli");
        Map<Path, Header> headers = new LinkedHashMap<>();
        for (Path m : maps) {
            try {
                Header h = Header.read(m);
                headers.put(m, h);
                System.out.printf("  %-14s %s | dibuat %s | %d tag | zoom %s%n",
                        m.getFileName(), h.bboxText(), h.tanggal(), h.poiTags.size() + h.wayTags.size(), h.zoomText());
            } catch (Exception e) {
                System.out.println("  [LEWATI] " + m.getFileName() + ": bukan peta Mapsforge (" + e.getMessage() + ")");
            }
        }
        if (headers.isEmpty()) return;

        // 2. Backup
        judul("2. Backup");
        Path bdir = BACKUP.resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        Files.createDirectories(bdir);
        for (Path m : headers.keySet()) Files.copy(m, bdir.resolve(m.getFileName()), StandardCopyOption.COPY_ATTRIBUTES);
        System.out.println("  Peta asli disalin ke " + BASE.relativize(bdir));

        // 3. Tools
        judul("3. Menyiapkan tools");
        Path osmosisDir = TOOLS.resolve("osmosis");
        Path writerJar = TOOLS.resolve("mapsforge-map-writer.jar");
        if (!DRY) {
            if (!Files.isDirectory(osmosisDir)) {
                Path zip = TOOLS.resolve("osmosis.zip");
                unduh(OSMOSIS_URL, zip);
                unzip(zip, osmosisDir);
                Files.delete(zip);
            } else System.out.println("  Osmosis sudah ada");
            if (!Files.exists(writerJar)) unduh(WRITER_URL, writerJar);
            else System.out.println("  mapsforge-map-writer sudah ada");
        }

        // 4. Data OSM
        judul("4. Data OpenStreetMap");
        long kosongGB = Files.getFileStore(BASE).getUsableSpace() / 1_000_000_000L;
        System.out.println("  Ruang kosong di drive tool: " + kosongGB + " GB (file sementara disimpan di folder tmp\\)");
        if (kosongGB < MIN_DISK_GB && !DRY) {
            System.out.println("  [BERHENTI] Butuh minimal " + MIN_DISK_GB + " GB kosong. Pindahkan folder tool ke drive yang lebih lega, atau kosongkan drive ini.");
            return;
        }
        Path pbf = DATA.resolve(PBF_URL.substring(PBF_URL.lastIndexOf('/') + 1));
        if (!DRY) siapkanPbf(pbf);

        // 5. Generate
        int ok = 0;
        for (Map.Entry<Path, Header> e : headers.entrySet()) {
            Path src = e.getKey(); Header h = e.getValue();
            String nama = src.getFileName().toString();
            judul("5. Generate " + nama);
            Path tagConf = TOOLS.resolve("tagmap-" + nama.replace(".map", "") + ".xml");
            Files.writeString(tagConf, h.tagMappingXml());
            Path out = HASIL.resolve(nama);
            Path tmp = HASIL.resolve(nama + ".tmp");
            List<String> cmd = perintahOsmosis(osmosisDir, writerJar, pbf, h, tagConf, tmp);
            if (DRY) { System.out.println("  [dry-run] " + String.join(" ", cmd)); continue; }
            Files.deleteIfExists(tmp);
            int rc = jalankanDenganProgress(cmd, HASIL.resolve("log-" + nama.replace(".map", "") + ".txt"));
            if (rc != 0 || !Files.exists(tmp)) { System.out.println("  [GAGAL] Osmosis keluar dengan kode " + rc); continue; }

            // 6. Verifikasi
            try {
                Header n = Header.read(tmp);
                if (!n.sameBbox(h)) throw new IOException("area berbeda");
                // samakan urutan tag dengan peta asli (firmware XOSS kemungkinan memakai nomor urut tag)
                String lewati = TagOrderFix.perbaiki(src, tmp);
                if (lewati != null) System.out.println("  Urutan tag: " + lewati);
                long a = Files.size(src), b = Files.size(tmp);
                Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
                System.out.printf("  [OK] %s  %s -> %s  (%.1f MB -> %.1f MB)%n", nama, h.tanggal(), n.tanggal(), a / 1e6, b / 1e6);
                if (b < a * 0.5) System.out.println("  [PERHATIAN] Hasil jauh lebih kecil dari asli. Cek dulu sebelum dipasang.");
                ok++;
            } catch (Exception ex) {
                System.out.println("  [GAGAL] Hasil tidak valid: " + ex.getMessage());
            }
        }
        judul("Selesai");
        System.out.println("  " + ok + " dari " + headers.size() + " peta berhasil. Hasil ada di folder: hasil\\");
        System.out.println("  Peta asli aman di: " + BASE.relativize(bdir));
    }

    // ---------- Progress ----------
    // Membaca output Osmosis, menampilkan ringkas: tahap, jumlah data, waktu berjalan.
    // Log lengkap disimpan ke hasil\log-<nama>.txt untuk dicek kalau gagal.
    static int jalankanDenganProgress(List<String> cmd, Path logFile) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        PROSES = p;
        long mulai = System.currentTimeMillis();
        final long[] terakhir = {mulai};
        final String[] tahap = {"Persiapan"};
        Thread detak = new Thread(() -> {
            try {
                while (p.isAlive()) {
                    Thread.sleep(5000);
                    if (System.currentTimeMillis() - terakhir[0] >= 60000) {
                        cetak(mulai, tahap[0] + " - masih bekerja, mohon tunggu...");
                        terakhir[0] = System.currentTimeMillis();
                    }
                }
            } catch (InterruptedException ignored) { }
        });
        detak.setDaemon(true); detak.start();
        System.out.println("  Tahap: 1/5 baca titik -> 2/5 baca garis -> 3/5 baca relasi -> 4/5 saring & susun -> 5/5 tulis peta");
        System.out.println("  Bisa makan beberapa jam di laptop. Jangan tutup jendela ini.");
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter log = new PrintWriter(Files.newBufferedWriter(logFile, StandardCharsets.UTF_8))) {
            String line; boolean sudahBaca = false; boolean diskPenuh = false; long cetakAdd = 0;
            java.util.regex.Pattern ansi = java.util.regex.Pattern.compile("\u001B\\[[0-9;]*[A-Za-z]");
            java.util.regex.Pattern laju = java.util.regex.Pattern.compile("([0-9]+)(?:\\.[0-9]+)? (?:entities|objects)/second");
            java.util.regex.Pattern add = java.util.regex.Pattern.compile("Add (nodes|ways|relations): ([0-9,.]+)");
            while ((line = r.readLine()) != null) {
                line = ansi.matcher(line).replaceAll("").trim();
                if (line.isEmpty()) continue;
                log.println(line); log.flush();
                String msg = line.startsWith("INFO: ") ? line.substring(6) : line;
                if (line.startsWith("SLF4J")) continue;
                java.util.regex.Matcher a = add.matcher(msg);
                if (msg.startsWith("Processing completion")) {
                    tahap[0] = "4/5 saring area & susun data";
                    cetak(mulai, tahap[0] + " (banyak pakai disk sementara)");
                    terakhir[0] = System.currentTimeMillis();
                } else if (msg.startsWith("Processing ") && !(msg.contains("Node") || msg.contains("Way") || msg.contains("Relation"))) {
                    // pesan Osmosis lain (mis. "Processing completed") tidak perlu ditampilkan
                } else if (msg.startsWith("Processing ")) {
                    String jenis = msg.contains("Relation") ? "3/5 baca relasi" : msg.contains("Way") ? "2/5 baca garis (jalan, sungai, area)"
                            : msg.contains("Node") ? "1/5 baca titik" : "Baca data";
                    tahap[0] = jenis; sudahBaca = true;
                    java.util.regex.Matcher v = laju.matcher(msg);
                    cetak(mulai, jenis + (v.find() ? " | " + angka(Long.parseLong(v.group(1))) + " data/detik" : ""));
                    terakhir[0] = System.currentTimeMillis();
                } else if (a.find()) {
                    tahap[0] = "4/5 saring area & susun data";
                    if (System.currentTimeMillis() - cetakAdd > 15000) {
                        String apa = a.group(1).equals("nodes") ? "titik" : a.group(1).equals("ways") ? "garis" : "relasi";
                        cetak(mulai, "4/5 susun data | " + angka(Long.parseLong(a.group(2).replaceAll("[,.]", ""))) + " " + apa);
                        cetakAdd = System.currentTimeMillis();
                    }
                    terakhir[0] = System.currentTimeMillis();
                } else if (line.startsWith("INFO: ") && sudahBaca && tahap[0].startsWith("4/5")) {
                    tahap[0] = "5/5 tulis peta";
                    cetak(mulai, "5/5 tulis peta (layar bisa diam beberapa menit)");
                    terakhir[0] = System.currentTimeMillis();
                } else if (line.startsWith("SEVERE") || line.startsWith("WARNING") || msg.startsWith("Caused by")
                        || (!line.startsWith("at ") && (msg.contains("Exception") || msg.contains("Error")))) {
                    System.out.println("  ! " + msg);
                    if (msg.contains("OutOfMemoryError"))
                        System.out.println("  -> RAM kurang. Jalankan ulang: XOSS-Map-Updater.bat --ram 4g (atau tutup aplikasi lain)");
                    if (msg.contains("not enough space") || msg.contains("No space left")) diskPenuh = true;
                }
            }
            if (diskPenuh) System.out.println("  -> Disk penuh. Kosongkan drive tempat folder tool ini berada (butuh +-" + MIN_DISK_GB + " GB).");
        }
        int rc = p.waitFor();
        PROSES = null;
        bersihkanTmp();
        cetak(mulai, rc == 0 ? "Generate selesai" : "Berhenti dengan error (lihat " + logFile.getFileName() + ")");
        return rc;
    }
    // Hapus file sementara Osmosis (bisa belasan GB) dari folder tmp\ milik tool ini saja
    static void bersihkanTmp() {
        if (TMP == null || !Files.isDirectory(TMP)) return;
        try (var w = Files.walk(TMP)) {
            w.sorted(Comparator.reverseOrder()).filter(x -> !x.equals(TMP)).forEach(x -> { try { Files.deleteIfExists(x); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }
    static void cetak(long mulai, String s) {
        long d = (System.currentTimeMillis() - mulai) / 1000;
        System.out.printf("  [%02d:%02d:%02d] %s%n", d / 3600, d / 60 % 60, d % 60, s);
    }
    static String angka(long n) {
        if (n >= 1_000_000) return String.format("%.1f juta", n / 1e6);
        if (n >= 1_000) return String.format("%.0f ribu", n / 1e3);
        return "" + n;
    }

    // ---------- Osmosis ----------
    static List<String> perintahOsmosis(Path osmosisDir, Path writerJar, Path pbf, Header h, Path tagConf, Path out) throws IOException {
        String java = Paths.get(System.getProperty("java.home"), "bin", isWin() ? "java.exe" : "java").toString();
        String sep = File.pathSeparator;
        StringBuilder cp = new StringBuilder();
        if (Files.isDirectory(osmosisDir)) {
            try (var s = Files.walk(osmosisDir)) {
                s.filter(f -> f.toString().endsWith(".jar")).sorted().forEach(f -> cp.append(f).append(sep));
            }
        }
        cp.append(writerJar);
        List<String> c = new ArrayList<>(List.of(java, "-Xmx" + RAM,
                "-Duser.language=en", "-Duser.country=US",
                "-Djava.io.tmpdir=" + TMP,
                "-Djava.util.logging.SimpleFormatter.format=%4$s: %5$s%6$s%n",
                "-cp", cp.toString(),
                "org.openstreetmap.osmosis.core.Osmosis",
                // Jalur A: semua data kecuali bangunan, lalu buang titik yang tidak dipakai garis mana pun
                // (bangunan = jutaan garis + ratusan juta titik yang tidak dipakai peta XOSS)
                "--rbf", "file=" + pbf, "workers=" + workers(),
                "--log-progress", "interval=15",
                "--tag-filter", "reject-ways", "building=*",
                "--used-node", "outPipe.0=jalan"));
        // Jalur B: titik POI yang berdiri sendiri (puncak, terminal, dll) supaya tidak ikut terbuang
        List<String> poiFilter = poiFilter(h);
        if (!poiFilter.isEmpty()) {
            c.addAll(List.of("--rbf", "file=" + pbf, "workers=" + workers(), "--tag-filter", "accept-nodes"));
            c.addAll(poiFilter);
            c.addAll(List.of("--tag-filter", "reject-ways", "--tag-filter", "reject-relations", "outPipe.0=poi",
                    "--merge", "inPipe.0=jalan", "inPipe.1=poi"));
        } else {
            c.addAll(List.of("--buffer", "inPipe.0=jalan"));
        }
        c.addAll(List.of(
                "--bounding-box", "top=" + h.maxLat(), "left=" + h.minLon(), "bottom=" + h.minLat(), "right=" + h.maxLon(),
                "completeWays=yes", "completeRelations=yes",
                "--mapfile-writer", "file=" + out,
                "bbox=" + h.minLat() + "," + h.minLon() + "," + h.maxLat() + "," + h.maxLon(),
                "type=hd", "zoom-interval-conf=" + h.zoomConf(), "tag-conf-file=" + tagConf,
                "threads=" + Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()))));
        // catat tanggal data OSM di metadata peta (tampil di "Info peta" > Komentar)
        if (Files.exists(pbf)) {
            String tglData = LocalDate.ofInstant(Files.getLastModifiedTime(pbf).toInstant(), ZoneId.systemDefault()).toString();
            c.add("comment=Data OpenStreetMap per " + tglData + " (" + pbf.getFileName() + "), dibuat dengan XOSS Map Updater");
        }
        if (h.lang != null && !h.lang.isEmpty()) c.add("preferred-languages=" + h.lang);
        if (h.startZoom >= 0) c.add("map-start-zoom=" + h.startZoom);
        return c;
    }

    static int workers() { return Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 2)); }

    /** Tag POI dari header peta asli, dikelompokkan per kunci: natural=peak amenity=bus_station,... */
    static List<String> poiFilter(Header h) {
        Map<String, List<String>> per = new LinkedHashMap<>();
        for (String t : h.poiTags) {
            int i = t.indexOf('='); if (i <= 0) continue;
            per.computeIfAbsent(t.substring(0, i), k -> new ArrayList<>()).add(t.substring(i + 1));
        }
        List<String> r = new ArrayList<>();
        per.forEach((k, v) -> r.add(k + "=" + String.join(",", v)));
        return r;
    }

    // ---------- Data OSM ----------
    static void siapkanPbf(Path pbf) throws Exception {
        if (Files.exists(pbf)) {
            Instant t = Files.getLastModifiedTime(pbf).toInstant();
            long hari = Duration.between(t, Instant.now()).toDays();
            if (hari < MAX_UMUR_DATA_HARI) {
                System.out.println("  Pakai data lokal (umur " + hari + " hari, batas " + MAX_UMUR_DATA_HARI + " hari)");
                return;
            }
            System.out.println("  Data lokal sudah " + hari + " hari, unduh ulang...");
        }
        Path tmp = pbf.resolveSibling(pbf.getFileName() + ".part");
        unduh(PBF_URL, tmp);
        Files.move(tmp, pbf, StandardCopyOption.REPLACE_EXISTING);
        Files.setLastModifiedTime(pbf, FileTime.from(Instant.now()));
    }

    // ---------- Unduh & unzip ----------
    static void unduh(String url, Path dest) throws Exception {
        System.out.println("  Mengunduh " + url);
        HttpClient c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofSeconds(30)).build();
        HttpResponse<InputStream> r = c.send(HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "xoss-map-updater").build(), HttpResponse.BodyHandlers.ofInputStream());
        if (r.statusCode() != 200) throw new IOException("Gagal unduh (HTTP " + r.statusCode() + "): " + url);
        long total = r.headers().firstValueAsLong("Content-Length").orElse(-1);
        try (InputStream in = r.body(); OutputStream out = new BufferedOutputStream(Files.newOutputStream(dest))) {
            byte[] buf = new byte[1 << 16]; long n = 0; int k; long last = 0;
            while ((k = in.read(buf)) > 0) {
                out.write(buf, 0, k); n += k;
                if (n - last > 20_000_000 || n == total) {
                    last = n;
                    System.out.printf("\r    %.0f MB%s", n / 1e6, total > 0 ? String.format(" / %.0f MB (%d%%)", total / 1e6, n * 100 / total) : "");
                }
            }
            if (total > 0 && n != total) throw new IOException("Unduhan terputus (" + n + " dari " + total + " byte)");
        }
        System.out.println();
    }

    static void unzip(Path zip, Path dest) throws IOException {
        Files.createDirectories(dest);
        try (ZipInputStream z = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                Path p = dest.resolve(e.getName()).normalize();
                if (!p.startsWith(dest)) throw new IOException("Isi zip mencurigakan: " + e.getName());
                if (e.isDirectory()) Files.createDirectories(p);
                else { Files.createDirectories(p.getParent()); Files.copy(z, p, StandardCopyOption.REPLACE_EXISTING); }
            }
        }
    }

    static boolean isWin() { return System.getProperty("os.name").toLowerCase().contains("win"); }
    static void judul(String s) { System.out.println("\n== " + s + " =="); }

    // ---------- Pembaca header Mapsforge ----------
    static class Header {
        int minLatE6, minLonE6, maxLatE6, maxLonE6, startZoom = -1;
        long created; String lang;
        List<String> poiTags = new ArrayList<>(), wayTags = new ArrayList<>();
        List<int[]> zooms = new ArrayList<>();
        private ByteBuffer b;

        static Header read(Path f) throws IOException {
            byte[] d = new byte[65536];
            int n;
            try (InputStream in = Files.newInputStream(f)) { n = in.readNBytes(d, 0, d.length); }
            Header h = new Header();
            h.b = ByteBuffer.wrap(d, 0, n);
            byte[] magic = new byte[20]; h.b.get(magic);
            if (!new String(magic, StandardCharsets.US_ASCII).equals("mapsforge binary OSM")) throw new IOException("magic salah");
            h.b.getInt(); int ver = h.b.getInt(); h.b.getLong(); h.created = h.b.getLong();
            if (ver < 3) throw new IOException("versi " + ver + " tidak didukung");
            h.minLatE6 = h.b.getInt(); h.minLonE6 = h.b.getInt(); h.maxLatE6 = h.b.getInt(); h.maxLonE6 = h.b.getInt();
            h.b.getShort(); h.str(); int flags = h.b.get() & 0xff;
            if ((flags & 0x40) != 0) h.b.getLong();
            if ((flags & 0x20) != 0) h.startZoom = h.b.get() & 0xff;
            if ((flags & 0x10) != 0) h.lang = h.str();
            if ((flags & 0x08) != 0) h.str();
            if ((flags & 0x04) != 0) h.str();
            int np = h.b.getShort() & 0xffff; for (int i = 0; i < np; i++) h.poiTags.add(h.str());
            int nw = h.b.getShort() & 0xffff; for (int i = 0; i < nw; i++) h.wayTags.add(h.str());
            int nz = h.b.get() & 0xff;
            for (int i = 0; i < nz; i++) {
                int base = h.b.get(), mn = h.b.get(), mx = h.b.get();
                h.b.getLong(); h.b.getLong();
                h.zooms.add(new int[]{base, mn, mx});
            }
            h.b = null;
            return h;
        }
        private int vbu() { int r = 0, s = 0; while (true) { int x = b.get() & 0xff; r |= (x & 0x7f) << s; s += 7; if ((x & 0x80) == 0) return r; } }
        private String str() { byte[] x = new byte[vbu()]; b.get(x); return new String(x, StandardCharsets.UTF_8); }

        String minLat() { return e6(minLatE6); } String minLon() { return e6(minLonE6); }
        String maxLat() { return e6(maxLatE6); } String maxLon() { return e6(maxLonE6); }
        static String e6(int v) { return new java.math.BigDecimal(v).movePointLeft(6).stripTrailingZeros().toPlainString(); }
        boolean sameBbox(Header o) {
            return Math.abs(minLatE6 - o.minLatE6) < 10 && Math.abs(minLonE6 - o.minLonE6) < 10
                && Math.abs(maxLatE6 - o.maxLatE6) < 10 && Math.abs(maxLonE6 - o.maxLonE6) < 10;
        }
        String bboxText() { return String.format("lat %s..%s, lon %s..%s", minLat(), maxLat(), minLon(), maxLon()); }
        String tanggal() { return LocalDate.ofInstant(Instant.ofEpochMilli(created), ZoneId.systemDefault()).toString(); }
        String zoomConf() {
            StringJoiner j = new StringJoiner(",");
            for (int[] z : zooms) { j.add("" + z[0]); j.add("" + z[1]); j.add("" + z[2]); }
            return j.toString();
        }
        String zoomText() { return zoomConf(); }

        String tagMappingXml() {
            StringBuilder s = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<tag-mapping xmlns=\"http://mapsforge.org/tag-mapping\" default-zoom-appear=\"16\" profile-name=\"xoss\">\n  <pois>\n");
            for (String t : poiTags) s.append(tag(t, true));
            s.append("  </pois>\n  <ways>\n");
            for (String t : wayTags) s.append(tag(t, false));
            return s.append("  </ways>\n</tag-mapping>\n").toString();
        }
        static String tag(String kv, boolean poi) {
            int i = kv.indexOf('=');
            String k = kv.substring(0, i), v = kv.substring(i + 1);
            return "    <osm-tag key=\"" + esc(k) + "\" value=\"" + esc(v) + "\" zoom-appear=\"" + zoomAppear(k, v, poi) + "\"/>\n";
        }
        static String esc(String x) { return x.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;"); }

        // Perkiraan zoom tampil (nilai aslinya tidak tersimpan di file .map)
        static final Map<String, Integer> Z = new HashMap<>();
        static {
            Object[][] t = {
                {"highway=motorway",6},{"highway=trunk",7},{"highway=primary",8},{"highway=secondary",9},{"highway=tertiary",10},
                {"highway=motorway_link",10},{"highway=trunk_link",10},{"highway=primary_link",11},{"highway=secondary_link",12},{"highway=tertiary_link",12},
                {"highway=unclassified",12},{"highway=residential",12},{"highway=road",12},{"highway=steps",14},{"highway=services",14},{"highway=raceway",14},
                {"natural=coastline",0},{"natural=water",10},{"waterway=river",9},{"waterway=canal",12},{"waterway=dam",14},{"waterway=riverbank",10},
                {"leisure=nature_reserve",11},{"boundary=national_park",10},{"natural=peak",13},{"place=city",6},{"place=town",8},{"place=village",11},
                {"amenity=bus_station",14},{"station=subway",15},{"railway=station",13},{"railway=rail",10}
            };
            for (Object[] r : t) Z.put((String) r[0], (Integer) r[1]);
        }
        static int zoomAppear(String k, String v, boolean poi) {
            Integer z = Z.get(k + "=" + v);
            if (z != null) return z;
            switch (k) {
                case "highway": return 13;
                case "landuse": case "leisure": case "natural": return 12;
                case "waterway": return 13;
                case "place": return 12;
                default: return poi ? 15 : 13;
            }
        }
    }

    // ---------- Jendela aplikasi ----------
    static class Gui {
        static void buka(String[] args) {
            javax.swing.SwingUtilities.invokeLater(() -> {
                try { javax.swing.UIManager.setLookAndFeel(javax.swing.UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) { }
                javax.swing.JFrame f = new javax.swing.JFrame("XOSS Map Updater");
                List<java.awt.Image> ikon = new ArrayList<>();
                for (int ukuran : new int[]{16, 24, 32, 48, 64, 128, 256}) {
                    java.net.URL u = XossMapUpdater.class.getResource("/icons/icon-" + ukuran + ".png");
                    if (u != null) ikon.add(new javax.swing.ImageIcon(u).getImage());
                }
                if (!ikon.isEmpty()) f.setIconImages(ikon);
                javax.swing.JTextArea area = new javax.swing.JTextArea(24, 90);
                area.setEditable(false);
                area.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 13));
                javax.swing.JLabel status = new javax.swing.JLabel("Siap. Taruh file .map di folder peta_asli lalu klik Mulai.");
                status.setBorder(javax.swing.BorderFactory.createEmptyBorder(6, 8, 6, 8));
                javax.swing.JButton mulai = new javax.swing.JButton("Mulai update");
                javax.swing.JButton folderAsli = new javax.swing.JButton("Buka peta_asli");
                javax.swing.JButton folderHasil = new javax.swing.JButton("Buka hasil");
                javax.swing.JButton preview = new javax.swing.JButton("Preview peta");
                javax.swing.JPanel tombol = new javax.swing.JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT));
                tombol.add(mulai); tombol.add(preview); tombol.add(folderAsli); tombol.add(folderHasil);
                f.add(tombol, java.awt.BorderLayout.NORTH);
                f.add(new javax.swing.JScrollPane(area), java.awt.BorderLayout.CENTER);
                f.add(status, java.awt.BorderLayout.SOUTH);

                PrintStream ps = new PrintStream(new AreaStream(area, status), true, StandardCharsets.UTF_8);
                System.setOut(ps); System.setErr(ps);

                folderAsli.addActionListener(e -> bukaFolder("peta_asli"));
                folderHasil.addActionListener(e -> bukaFolder("hasil"));
                preview.addActionListener(e -> {
                    List<Path> peta = new ArrayList<>();
                    for (String dir : new String[]{"peta_asli", "hasil", "hasil-kontur"}) {
                        try (DirectoryStream<Path> ds = Files.newDirectoryStream(Paths.get(dir).toAbsolutePath(), "*.map")) {
                            List<Path> l = new ArrayList<>(); ds.forEach(l::add); Collections.sort(l); peta.addAll(l);
                        } catch (IOException ignored) { }
                    }
                    MapPreview.buka(f, peta);
                });
                mulai.addActionListener(e -> {
                    mulai.setEnabled(false);
                    SEDANG_JALAN = true;
                    area.setText("");
                    Thread t = new Thread(() -> {
                        try { jalankan(args); }
                        catch (Exception ex) { System.out.println("\n[ERROR] " + ex); }
                        finally {
                            SEDANG_JALAN = false;
                            javax.swing.SwingUtilities.invokeLater(() -> { mulai.setEnabled(true); mulai.setText("Jalankan lagi"); });
                        }
                    });
                    t.setDaemon(true); t.start();
                });

                f.setDefaultCloseOperation(javax.swing.JFrame.DO_NOTHING_ON_CLOSE);
                f.addWindowListener(new java.awt.event.WindowAdapter() {
                    @Override public void windowClosing(java.awt.event.WindowEvent e) {
                        if (SEDANG_JALAN) {
                            Object[] opsi = {"Lanjutkan proses", "Ya, batalkan & tutup"};
                            int pilih = javax.swing.JOptionPane.showOptionDialog(f,
                                    "Update peta masih berjalan.\n\nKalau ditutup sekarang, proses dibatalkan dan harus diulang dari awal.\n"
                                    + "Peta asli tetap aman di folder backup.\n\nYakin mau menutup?",
                                    "Proses belum selesai", javax.swing.JOptionPane.YES_NO_OPTION, javax.swing.JOptionPane.WARNING_MESSAGE,
                                    null, opsi, opsi[0]);
                            if (pilih != 1) return;
                            hentikanProses();
                        }
                        f.dispose();
                        System.exit(0);
                    }
                });
                f.pack(); f.setLocationRelativeTo(null); f.setVisible(true);
            });
        }

        static void bukaFolder(String nama) {
            try {
                Path p = Paths.get(nama).toAbsolutePath();
                Files.createDirectories(p);
                java.awt.Desktop.getDesktop().open(p.toFile());
            } catch (Exception ex) { System.out.println("Tidak bisa membuka folder: " + ex.getMessage()); }
        }
    }

    // Mengalirkan output ke jendela: baris utuh ke area log, baris yang sedang ditulis (progress unduhan) ke status bar
    static class AreaStream extends OutputStream {
        private final javax.swing.JTextArea area; private final javax.swing.JLabel status;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        AreaStream(javax.swing.JTextArea a, javax.swing.JLabel s) { area = a; status = s; }
        private String sisaCR = null;   // isi baris sebelum '\r' (Windows: "\r\n" = akhir baris biasa)
        @Override public synchronized void write(int b) {
            if (b == '\n') {
                String line = buf.size() > 0 || sisaCR == null ? buf.toString(StandardCharsets.UTF_8) : sisaCR;
                buf.reset(); sisaCR = null;
                javax.swing.SwingUtilities.invokeLater(() -> {
                    area.append(line + "\n");
                    area.setCaretPosition(area.getDocument().getLength());
                    if (!line.isBlank()) status.setText(line.trim());
                });
            } else if (b == '\r') {
                String line = buf.toString(StandardCharsets.UTF_8); buf.reset();
                sisaCR = line;
                if (!line.isBlank()) javax.swing.SwingUtilities.invokeLater(() -> status.setText(line.trim()));
            } else { sisaCR = null; buf.write(b); }
        }
    }
}
