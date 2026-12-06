// Preview peta Mapsforge (.map) tanpa library tambahan: baca tile langsung dari file lalu gambar dengan Java2D.
// Spesifikasi format: github.com/mapsforge/mapsforge/blob/master/docs/Specification-Binary-Map-File.md

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import javax.swing.*;

public class MapPreview {

    // ================= Pembaca file =================
    static class MapFile implements Closeable {
        final Path path; final RandomAccessFile raf;
        int minLatE6, minLonE6, maxLatE6, maxLonE6; long created; boolean debug;
        int version, tileSize, startZoom = -1; long fileSize; String projection, lang, comment, createdBy;
        double startLat = Double.NaN, startLon = Double.NaN; List<int[]> zoomIntervals = new ArrayList<>();
        String[] poiTags, wayTags;
        int baseZoom, minZoom, maxZoom; long subStart, subSize;
        int tileLeft, tileTop, tileRight, tileBottom;

        MapFile(Path p) throws IOException {
            path = p; raf = new RandomAccessFile(p.toFile(), "r");
            byte[] h = new byte[65536]; raf.seek(0); int n = raf.read(h);
            Buf b = new Buf(h, 0, n);
            String magic = new String(h, 0, 20, StandardCharsets.US_ASCII);
            if (!magic.equals("mapsforge binary OSM")) throw new IOException("bukan file Mapsforge");
            b.pos = 20; b.int32(); int ver = b.int32(); version = ver; fileSize = b.int64(); created = b.int64();
            if (ver != 3) throw new IOException("versi format " + ver + " belum didukung preview");
            minLatE6 = b.int32(); minLonE6 = b.int32(); maxLatE6 = b.int32(); maxLonE6 = b.int32();
            tileSize = b.int16(); projection = b.str(); int flags = b.u8(); debug = (flags & 0x80) != 0;
            if ((flags & 0x40) != 0) { startLat = b.int32() / 1e6; startLon = b.int32() / 1e6; }
            if ((flags & 0x20) != 0) startZoom = b.u8();
            if ((flags & 0x10) != 0) lang = b.str();
            if ((flags & 0x08) != 0) comment = b.str();
            if ((flags & 0x04) != 0) createdBy = b.str();
            poiTags = new String[b.int16()]; for (int i = 0; i < poiTags.length; i++) poiTags[i] = b.str();
            wayTags = new String[b.int16()]; for (int i = 0; i < wayTags.length; i++) wayTags[i] = b.str();
            int nz = b.u8();
            // preview memakai sub-file dengan rentang zoom paling detail
            for (int i = 0; i < nz; i++) {
                int bz = b.u8(), mn = b.u8(), mx = b.u8(); long st = b.int64(), sz = b.int64();
                zoomIntervals.add(new int[]{bz, mn, mx});
                if (i == 0 || mx > maxZoom) { baseZoom = bz; minZoom = mn; maxZoom = mx; subStart = st; subSize = sz; }
            }
            tileLeft = lonToTileX(minLonE6 / 1e6, baseZoom); tileRight = lonToTileX(maxLonE6 / 1e6, baseZoom);
            tileTop = latToTileY(maxLatE6 / 1e6, baseZoom); tileBottom = latToTileY(minLatE6 / 1e6, baseZoom);
        }

        int tilesWide() { return tileRight - tileLeft + 1; }

        /** Baca satu tile (koordinat tile di baseZoom). Hanya objek yang tampil sampai zoom 'z'. */
        synchronized Tile readTile(int tx, int ty, int z) throws IOException {
            Tile t = new Tile(); t.x = tx; t.y = ty;
            if (tx < tileLeft || tx > tileRight || ty < tileTop || ty > tileBottom) return t;
            long idx = (long) (ty - tileTop) * tilesWide() + (tx - tileLeft);
            long idxStart = subStart + (debug ? 16 : 0);
            raf.seek(idxStart + idx * 5);
            byte[] e = new byte[10]; raf.readFully(e, 0, 5);
            long total = (long) tilesWide() * (tileBottom - tileTop + 1);
            long next;
            if (idx + 1 < total) { raf.readFully(e, 5, 5); next = five(e, 5) & 0x7FFFFFFFFFL; }
            else next = subSize;
            long v = five(e, 0); t.water = (v & 0x8000000000L) != 0; long off = v & 0x7FFFFFFFFFL;
            int len = (int) (next - off);
            if (len <= 0) return t;
            byte[] d = new byte[len]; raf.seek(subStart + off); raf.readFully(d);
            Buf b = new Buf(d, 0, len);
            if (debug) b.pos += 32;
            int rows = maxZoom - minZoom + 1, zr = Math.max(0, Math.min(rows - 1, z - minZoom));
            int pois = 0, ways = 0;
            for (int r = 0; r < rows; r++) { int p = b.vu(), w = b.vu(); if (r <= zr) { pois += p; ways += w; } }
            int firstWay = b.vu(); int afterField = b.pos;
            double lat0 = tileYToLat(ty, baseZoom), lon0 = tileXToLon(tx, baseZoom);
            int la0 = (int) Math.round(lat0 * 1e6), lo0 = (int) Math.round(lon0 * 1e6);
            for (int i = 0; i < pois; i++) {
                if (debug) b.pos += 32;
                Poi p = new Poi(); p.lat = (la0 + b.vs()) / 1e6; p.lon = (lo0 + b.vs()) / 1e6;
                int sp = b.u8(); int nt = sp & 0x0F; p.tags = new int[nt];
                for (int k = 0; k < nt; k++) p.tags[k] = b.vu();
                int f = b.u8();
                if ((f & 0x80) != 0) p.name = b.str();
                if ((f & 0x40) != 0) b.str();
                if ((f & 0x20) != 0) b.vs();
                t.pois.add(p);
            }
            b.pos = afterField + firstWay;
            for (int i = 0; i < ways; i++) {
                if (debug) b.pos += 32;
                int size = b.vu(); int end = b.pos + size;
                b.pos += 2; // sub-tile bitmap
                Way w = new Way(); int sp = b.u8(); w.layer = (sp >> 4) - 5; int nt = sp & 0x0F; w.tags = new int[nt];
                for (int k = 0; k < nt; k++) w.tags[k] = b.vu();
                int f = b.u8();
                if ((f & 0x80) != 0) w.name = b.str();
                if ((f & 0x40) != 0) b.str();
                if ((f & 0x20) != 0) w.ref = b.str();
                if ((f & 0x10) != 0) { b.vs(); b.vs(); }
                int blocks = (f & 0x08) != 0 ? b.vu() : 1;
                boolean dd = (f & 0x04) != 0;
                for (int bl = 0; bl < blocks; bl++) {
                    int segs = b.vu();
                    for (int s = 0; s < segs; s++) {
                        int nn = b.vu(); double[] c = new double[nn * 2];
                        int lat = la0 + b.vs(), lon = lo0 + b.vs(); c[0] = lat / 1e6; c[1] = lon / 1e6;
                        int dlat = 0, dlon = 0;
                        for (int k = 1; k < nn; k++) {
                            int a = b.vs(), o = b.vs();
                            if (dd) { dlat += a; dlon += o; lat += dlat; lon += dlon; }
                            else { lat += a; lon += o; }
                            c[k * 2] = lat / 1e6; c[k * 2 + 1] = lon / 1e6;
                        }
                        w.coords.add(c);
                    }
                }
                b.pos = end;
                t.ways.add(w);
            }
            return t;
        }
        static long five(byte[] e, int o) {
            long v = 0; for (int i = 0; i < 5; i++) v = (v << 8) | (e[o + i] & 0xff); return v;
        }
        @Override public void close() throws IOException { raf.close(); }
    }

    static class Tile { int x, y; boolean water; List<Poi> pois = new ArrayList<>(); List<Way> ways = new ArrayList<>(); }
    static class Poi { double lat, lon; int[] tags; String name; }
    static class Way { int layer; int[] tags; String name, ref; List<double[]> coords = new ArrayList<>(); }

    static class Buf {
        final byte[] d; int pos; final int lim;
        Buf(byte[] d, int pos, int lim) { this.d = d; this.pos = pos; this.lim = lim; }
        int u8() { return d[pos++] & 0xff; }
        int int16() { int v = ((d[pos] & 0xff) << 8) | (d[pos + 1] & 0xff); pos += 2; return v; }
        int int32() { int v = 0; for (int i = 0; i < 4; i++) v = (v << 8) | (d[pos++] & 0xff); return v; }
        long int64() { long v = 0; for (int i = 0; i < 8; i++) v = (v << 8) | (d[pos++] & 0xff); return v; }
        int vu() { int r = 0, s = 0; while (true) { int x = d[pos++] & 0xff; if ((x & 0x80) == 0) return r | (x << s); r |= (x & 0x7f) << s; s += 7; } }
        int vs() {
            int r = 0, s = 0;
            while (true) {
                int x = d[pos++] & 0xff;
                if ((x & 0x80) == 0) { r |= (x & 0x3f) << s; return (x & 0x40) != 0 ? -r : r; }
                r |= (x & 0x7f) << s; s += 7;
            }
        }
        String str() { int n = vu(); String s = new String(d, pos, n, StandardCharsets.UTF_8); pos += n; return s; }
    }

    // ================= Proyeksi Mercator =================
    static int lonToTileX(double lon, int z) { return (int) Math.min((1 << z) - 1, Math.floor((lon + 180) / 360 * (1 << z))); }
    static int latToTileY(double lat, int z) {
        double s = Math.sin(Math.toRadians(lat));
        double y = (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * (1 << z);
        return (int) Math.max(0, Math.min((1 << z) - 1, Math.floor(y)));
    }
    static double tileXToLon(int x, int z) { return x * 360.0 / (1 << z) - 180; }
    static double tileYToLat(int y, int z) { double n = Math.PI - 2 * Math.PI * y / (1 << z); return Math.toDegrees(Math.atan(Math.sinh(n))); }
    static double px(double lon, double scale) { return (lon + 180) / 360 * scale; }
    static double py(double lat, double scale) {
        double s = Math.sin(Math.toRadians(Math.max(-85, Math.min(85, lat))));
        return (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * scale;
    }
    static double lonOf(double x, double scale) { return x / scale * 360 - 180; }
    static double latOf(double y, double scale) { double n = Math.PI - 2 * Math.PI * y / scale; return Math.toDegrees(Math.atan(Math.sinh(n))); }

    // ================= Gaya gambar =================
    static final Color LAND = new Color(0xF2EFE9), SEA = new Color(0xAAD3DF), WATER = new Color(0xAAD3DF),
            PARK = new Color(0xC8E6B0), GRASS = new Color(0xDDEFC9), WATERLINE = new Color(0x6FA8DC);

    static class Style { Color color, casing; float width; boolean area; int order; }

    static Style style(String tag) {
        Style s = new Style();
        String k = tag.substring(0, tag.indexOf('=')), v = tag.substring(tag.indexOf('=') + 1);
        switch (k) {
            case "highway":
                switch (v.replace("_link", "")) {
                    case "motorway": set(s, 0xE892A2, 3.2f, 90); break;
                    case "trunk": set(s, 0xF9B29C, 3.0f, 85); break;
                    case "primary": set(s, 0xFCD6A4, 2.8f, 80); break;
                    case "secondary": set(s, 0xF7FABF, 2.4f, 75); break;
                    case "tertiary": set(s, 0xFFFFFF, 2.0f, 70); break;
                    case "residential": case "unclassified": case "road": case "living_street": set(s, 0xFFFFFF, 1.4f, 60); break;
                    case "service": case "services": set(s, 0xFFFFFF, 1.0f, 55); break;
                    case "track": set(s, 0xA67C52, 1.0f, 50); s.casing = null; break;
                    case "cycleway": set(s, 0x3D7EFF, 1.0f, 52); s.casing = null; break;
                    case "construction": set(s, 0xBBBBBB, 1.2f, 50); s.casing = null; break;
                    default: set(s, 0xE07A5F, 0.8f, 45); s.casing = null; // path, footway, steps, dll
                }
                if (s.casing == null && s.width >= 1.4f) s.casing = new Color(0x999999);
                return s;
            case "waterway": s.color = WATERLINE; s.width = v.equals("river") || v.equals("canal") ? 2.0f : 1.0f; s.order = 30; return s;
            case "natural":
                if (v.equals("water")) { s.color = WATER; s.area = true; s.order = 20; return s; }
                if (v.equals("coastline")) { s.color = WATERLINE; s.width = 1.2f; s.order = 31; return s; }
                s.color = GRASS; s.area = true; s.order = 10; return s;
            case "leisure": case "landuse":
                s.color = v.equals("park") || v.equals("nature_reserve") ? PARK : GRASS; s.area = true; s.order = 10; return s;
            case "contour_ext": case "contour":
                s.color = new Color(0xB07A4A); s.width = v.endsWith("major") ? 1.0f : v.endsWith("medium") ? 0.7f : 0.45f; s.order = 15; return s;
            default: s.color = new Color(0xCCCCCC); s.width = 0.8f; s.order = 40; return s;
        }
    }
    static void set(Style s, int rgb, float w, int order) { s.color = new Color(rgb); s.width = w; s.order = order; s.casing = new Color(0xB0A89E); }

    // ================= Penggambar =================
    /** Gambar area peta: pusat (lat,lon), zoom tampilan, ukuran gambar. */
    static void render(Graphics2D g, MapFile m, Map<Long, Tile> cache, double cLat, double cLon, double zoom, int w, int h) throws IOException {
        double scale = 256 * Math.pow(2, zoom);
        double ox = px(cLon, scale) - w / 2.0, oy = py(cLat, scale) - h / 2.0;
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(0xDDDDDD)); g.fillRect(0, 0, w, h);
        int bz = m.baseZoom;
        double bScale = 256 * Math.pow(2, bz);
        int tx0 = (int) Math.floor((ox) / scale * (1 << bz)), tx1 = (int) Math.floor((ox + w) / scale * (1 << bz));
        int ty0 = (int) Math.floor((oy) / scale * (1 << bz)), ty1 = (int) Math.floor((oy + h) / scale * (1 << bz));
        tx0 = Math.max(tx0, m.tileLeft); tx1 = Math.min(tx1, m.tileRight);
        ty0 = Math.max(ty0, m.tileTop); ty1 = Math.min(ty1, m.tileBottom);
        int zq = (int) Math.floor(zoom);
        Style[] wayStyle = new Style[m.wayTags.length];
        for (int i = 0; i < wayStyle.length; i++) wayStyle[i] = style(m.wayTags[i]);
        List<Tile> tiles = new ArrayList<>();
        for (int ty = ty0; ty <= ty1; ty++)
            for (int tx = tx0; tx <= tx1; tx++) {
                long key = ((long) zq << 40) | ((long) tx << 20) | ty;
                Tile t = cache.get(key);
                if (t == null) { t = m.readTile(tx, ty, zq); cache.put(key, t); }
                tiles.add(t);
                // dasar tile: laut atau darat
                double x0 = tx * scale / (1 << bz) - ox, y0 = ty * scale / (1 << bz) - oy, sz = scale / (1 << bz);
                g.setColor(t.water ? SEA : LAND);
                g.fill(new Rectangle2D.Double(x0, y0, sz + 1, sz + 1));
            }
        // kumpulkan semua way lalu gambar per lapisan
        List<Object[]> items = new ArrayList<>();
        for (Tile t : tiles)
            for (Way wy : t.ways) {
                Style best = null;
                for (int tg : wy.tags) if (tg < wayStyle.length && (best == null || wayStyle[tg].order > best.order)) best = wayStyle[tg];
                if (best == null) continue;
                items.add(new Object[]{best, wy});
            }
        items.sort(Comparator.comparingInt(o -> ((Style) o[0]).order * 100 + ((Way) o[1]).layer));
        float lw = (float) Math.max(0.5, Math.pow(2, zoom - 14) * 2.2);
        // area dulu
        for (Object[] it : items) {
            Style s = (Style) it[0]; if (!s.area) continue;
            Path2D path = toPath((Way) it[1], scale, ox, oy, true);
            g.setColor(s.color); g.fill(path);
        }
        // garis tepi (casing) lalu isi jalan
        for (int pass = 0; pass < 2; pass++)
            for (Object[] it : items) {
                Style s = (Style) it[0]; if (s.area) continue;
                if (pass == 0 && s.casing == null) continue;
                Path2D path = toPath((Way) it[1], scale, ox, oy, false);
                float width = s.width * lw * (pass == 0 ? 1f : 0.72f) + (pass == 0 ? 0.8f : 0f);
                if (s.casing == null) width = s.width * lw * 0.8f;
                g.setColor(pass == 0 ? s.casing : s.color);
                g.setStroke(new BasicStroke(Math.max(0.6f, width), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.draw(path);
            }
        // label nama: jalan besar dulu, tidak boleh saling tumpuk
        if (zoom >= 13) {
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
            FontMetrics fm = g.getFontMetrics();
            List<Rectangle> terpakai = new ArrayList<>();
            Set<String> sudah = new HashSet<>();
            int minOrder = zoom >= 16 ? 55 : zoom >= 15 ? 60 : zoom >= 14 ? 70 : 75;
            List<Object[]> urut = new ArrayList<>(items);
            urut.sort((x, y) -> ((Style) y[0]).order - ((Style) x[0]).order);
            for (Object[] it : urut) {
                Way wy = (Way) it[1]; Style s = (Style) it[0];
                if (wy.name == null || s.area || s.order < minOrder || sudah.contains(wy.name)) continue;
                double[] c = wy.coords.get(0); int mid = (c.length / 2) & ~1;
                double x = px(c[mid + 1], scale) - ox, y = py(c[mid], scale) - oy;
                int tw = fm.stringWidth(wy.name);
                Rectangle r = new Rectangle((int) x - tw / 2 - 3, (int) y - 12, tw + 6, 16);
                if (r.x < 0 || r.y < 0 || r.x + r.width > w || r.y + r.height > h) continue;
                if (bentrok(terpakai, r)) continue;
                terpakai.add(r); sudah.add(wy.name);
                outlineText(g, wy.name, (int) x - tw / 2, (int) y);
            }
            if (zoom >= 14)
                for (Object[] it : items) {
                    Way wy = (Way) it[1]; Style s = (Style) it[0];
                    if (s.order != 15 || wy.name == null || s.width < 0.7f) continue;
                    double[] c = wy.coords.get(0); int mid = (c.length / 2) & ~1;
                    double x = px(c[mid + 1], scale) - ox, y = py(c[mid], scale) - oy;
                    String lbl = wy.name + " m"; int tw = fm.stringWidth(lbl);
                    Rectangle r = new Rectangle((int) x - tw / 2 - 2, (int) y - 11, tw + 4, 14);
                    if (r.x < 0 || r.y < 0 || r.x + r.width > w || r.y + r.height > h || bentrok(terpakai, r)) continue;
                    terpakai.add(r);
                    g.setColor(new Color(255, 255, 255, 200)); g.fill(r);
                    g.setColor(new Color(0x8B5A2B)); g.drawString(lbl, (int) x - tw / 2, (int) y);
                }
            if (zoom >= 14)
                for (Tile t : tiles)
                    for (Poi p : t.pois) {
                        double x = px(p.lon, scale) - ox, y = py(p.lat, scale) - oy;
                        if (x < 0 || y < 0 || x > w || y > h) continue;
                        g.setColor(new Color(0x8B4513)); g.fill(new Ellipse2D.Double(x - 3, y - 3, 6, 6));
                        if (p.name == null) continue;
                        int tw = fm.stringWidth(p.name);
                        Rectangle r = new Rectangle((int) x + 4, (int) y - 15, tw + 4, 16);
                        if (bentrok(terpakai, r)) continue;
                        terpakai.add(r);
                        outlineText(g, p.name, (int) x + 6, (int) y - 4);
                    }
        }
    }
    static boolean bentrok(List<Rectangle> rs, Rectangle r) { for (Rectangle q : rs) if (q.intersects(r)) return true; return false; }
    static void outlineText(Graphics2D g, String s, int x, int y) {
        g.setColor(new Color(255, 255, 255, 220));
        for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) g.drawString(s, x + dx, y + dy);
        g.setColor(new Color(0x333333)); g.drawString(s, x, y);
    }
    static Path2D toPath(Way w, double scale, double ox, double oy, boolean close) {
        Path2D p = new Path2D.Double(Path2D.WIND_EVEN_ODD);
        for (double[] c : w.coords) {
            for (int i = 0; i < c.length; i += 2) {
                double x = px(c[i + 1], scale) - ox, y = py(c[i], scale) - oy;
                if (i == 0) p.moveTo(x, y); else p.lineTo(x, y);
            }
            if (close) p.closePath();
        }
        return p;
    }

    // ================= Jendela preview =================
    static class Viewer extends JPanel {
        MapFile map; final Map<Long, Tile> cache = new LinkedHashMap<>(4000, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Long, Tile> e) { return size() > 3000; }
        };
        double cLat, cLon, zoom = 12; BufferedImage img; volatile boolean sibuk; Point drag; JLabel info;
        javax.swing.Timer debounce;

        Viewer(JLabel info) {
            this.info = info;
            setPreferredSize(new Dimension(900, 620));
            debounce = new javax.swing.Timer(250, e -> gambarUlang()); debounce.setRepeats(false);
            MouseAdapter ma = new MouseAdapter() {
                public void mousePressed(MouseEvent e) { drag = e.getPoint(); }
                public void mouseDragged(MouseEvent e) {
                    if (drag == null || map == null) return;
                    double scale = 256 * Math.pow(2, zoom);
                    double x = px(cLon, scale) - (e.getX() - drag.x), y = py(cLat, scale) - (e.getY() - drag.y);
                    cLon = lonOf(x, scale); cLat = latOf(y, scale);
                    offX += e.getX() - drag.x; offY += e.getY() - drag.y; drag = e.getPoint();
                    repaint(); debounce.restart();
                }
                public void mouseReleased(MouseEvent e) { drag = null; debounce.restart(); }
                public void mouseWheelMoved(MouseWheelEvent e) { ubahZoom(-e.getWheelRotation()); }
            };
            addMouseListener(ma); addMouseMotionListener(ma); addMouseWheelListener(ma);
            addComponentListener(new ComponentAdapter() { public void componentResized(ComponentEvent e) { debounce.restart(); } });
        }
        int offX, offY;   // pergeseran gambar lama selama menunggu gambar baru

        void ubahZoom(int d) {
            if (map == null) return;
            zoom = Math.max(8, Math.min(17, zoom + d)); img = null; offX = offY = 0;
            info.setText(" Zoom " + (int) zoom + (zoom < 11 ? "  (zoom jauh: hanya jalan besar, bisa agak lama)" : ""));
            debounce.restart();
        }

        void buka(MapFile m, boolean pertahankanPosisi) {
            MapFile lama = map; map = m; cache.clear();
            if (!pertahankanPosisi) {
                cLat = (m.minLatE6 + m.maxLatE6) / 2e6; cLon = (m.minLonE6 + m.maxLonE6) / 2e6; zoom = 12;
            }
            if (lama != null && lama != m) try { lama.close(); } catch (IOException ignored) { }
            gambarUlang();
        }
        void ke(double lat, double lon, double z) { cLat = lat; cLon = lon; zoom = z; gambarUlang(); }

        void gambarUlang() {
            if (map == null || getWidth() <= 0) return;
            final int w = getWidth(), h = getHeight();
            final double la = cLat, lo = cLon, z = zoom; final MapFile m = map;
            sibuk = true; repaint();
            new Thread(() -> {
                BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = bi.createGraphics();
                try { synchronized (cache) { render(g, m, cache, la, lo, z, w, h); } }
                catch (Exception ex) { g.setColor(Color.RED); g.drawString("Gagal menggambar: " + ex, 10, 20); }
                g.dispose();
                SwingUtilities.invokeLater(() -> {
                    if (m == map && la == cLat && lo == cLon && z == zoom) { img = bi; sibuk = false; offX = offY = 0; }
                    repaint();
                });
            }, "render").start();
        }

        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            if (img != null) {
                g.setColor(new Color(0xDDDDDD)); g.fillRect(0, 0, getWidth(), getHeight());
                g.drawImage(img, offX, offY, null);   // saat digeser: gambar lama ikut bergeser dulu
            } else {
                g.setColor(new Color(0xEEEEEE)); g.fillRect(0, 0, getWidth(), getHeight());
            }
            if (sibuk) {
                g.setColor(new Color(0, 0, 0, 140)); g.fillRoundRect(10, 10, 130, 26, 10, 10);
                g.setColor(Color.WHITE); g.drawString("Menggambar...", 22, 28);
            }
        }
    }

    // ================= Info / metadata peta =================
    static final java.time.format.DateTimeFormatter TGL = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", new Locale("id"));
    static String tgl(long ms) { return java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms), java.time.ZoneId.systemDefault()).format(TGL); }

    static String[][] metadata(Path p) throws IOException {
        try (MapFile m = new MapFile(p)) {
            StringJoiner zi = new StringJoiner("; ");
            for (int[] z : m.zoomIntervals) zi.add("dasar " + z[0] + ", tampil " + z[1] + "-" + z[2]);
            long umur = java.time.Duration.between(java.time.Instant.ofEpochMilli(m.created), java.time.Instant.now()).toDays();
            double lebarKm = (m.maxLonE6 - m.minLonE6) / 1e6 * 111.32 * Math.cos(Math.toRadians((m.minLatE6 + m.maxLatE6) / 2e6));
            double tinggiKm = (m.maxLatE6 - m.minLatE6) / 1e6 * 110.57;
            return new String[][]{
                {"File", p.getParent().getFileName() + "\\" + p.getFileName()},
                {"Tanggal peta dibuat", tgl(m.created) + "  (" + umur + " hari lalu)"},
                {"Tanggal file di PC", tgl(Files.getLastModifiedTime(p).toMillis())},
                {"Ukuran", String.format("%.1f MB", Files.size(p) / 1e6)},
                {"Dibuat dengan", m.createdBy == null ? "-" : m.createdBy},
                {"Format", "Mapsforge v" + m.version + ", proyeksi " + m.projection + ", tile " + m.tileSize + " px"},
                {"Batas utara / selatan", String.format("%.4f\u00b0 / %.4f\u00b0", m.maxLatE6 / 1e6, m.minLatE6 / 1e6)},
                {"Batas barat / timur", String.format("%.4f\u00b0 / %.4f\u00b0", m.minLonE6 / 1e6, m.maxLonE6 / 1e6)},
                {"Luas cakupan", String.format("\u00b1 %,.0f x %,.0f km", lebarKm, tinggiKm)},
                {"Level zoom", zi.toString()},
                {"Jumlah tile data", String.format("%,d", (long) m.tilesWide() * (m.tileBottom - m.tileTop + 1))},
                {"Jenis titik (POI)", m.poiTags.length + ": " + String.join(", ", m.poiTags)},
                {"Jenis garis/area", m.wayTags.length + " jenis"},
                {"Bahasa nama", m.lang == null ? "bawaan (nama lokal)" : m.lang},
                {"Posisi awal", Double.isNaN(m.startLat) ? "-" : String.format("%.4f, %.4f", m.startLat, m.startLon) + (m.startZoom >= 0 ? " zoom " + m.startZoom : "")},
                {"Komentar", m.comment == null ? "-" : m.comment},
            };
        }
    }

    /** Tabel metadata semua peta dengan nama file yang sama, berdampingan. */
    static void tampilkanInfo(Component parent, List<Path> files, Path aktif) {
        List<Path> kolom = new ArrayList<>();
        for (Path p : files) if (p.getFileName().equals(aktif.getFileName())) kolom.add(p);
        List<String[][]> data = new ArrayList<>();
        List<Set<String>> wayTags = new ArrayList<>();
        try {
            for (Path p : kolom) {
                data.add(metadata(p));
                try (MapFile m = new MapFile(p)) { wayTags.add(new TreeSet<>(Arrays.asList(m.wayTags))); }
            }
        } catch (Exception ex) { JOptionPane.showMessageDialog(parent, "Gagal membaca metadata: " + ex.getMessage()); return; }
        int rows = data.get(0).length;
        String[] judul = new String[kolom.size() + 1]; judul[0] = "Keterangan";
        for (int i = 0; i < kolom.size(); i++) { String dn = kolom.get(i).getParent().getFileName().toString(); judul[i + 1] = dn.equals("hasil") ? "Hasil update" : dn.equals("hasil-kontur") ? "Hasil + kontur" : "Peta asli"; }
        Object[][] isi = new Object[rows][judul.length];
        for (int r = 0; r < rows; r++) {
            isi[r][0] = data.get(0)[r][0];
            for (int c = 0; c < kolom.size(); c++) isi[r][c + 1] = data.get(c)[r][1];
        }
        JTable t = new JTable(isi, judul) { public boolean isCellEditable(int r, int c) { return false; } };
        t.setRowHeight(22); t.getColumnModel().getColumn(0).setPreferredWidth(150);
        for (int c = 1; c < judul.length; c++) t.getColumnModel().getColumn(c).setPreferredWidth(330);
        // tandai baris yang berbeda
        t.setDefaultRenderer(Object.class, new javax.swing.table.DefaultTableCellRenderer() {
            public Component getTableCellRendererComponent(JTable tb, Object v, boolean sel, boolean foc, int r, int c) {
                Component comp = super.getTableCellRendererComponent(tb, v, sel, foc, r, c);
                boolean beda = false;
                for (int k = 2; k < tb.getColumnCount(); k++) if (!Objects.equals(tb.getValueAt(r, 1), tb.getValueAt(r, k))) beda = true;
                if (!sel) comp.setBackground(c > 0 && beda ? new Color(0xFFF4D6) : Color.WHITE);
                if (comp instanceof JComponent) ((JComponent) comp).setToolTipText(v == null ? null : v.toString());
                return comp;
            }
        });
        StringBuilder catatan = new StringBuilder();
        for (int k = 1; k < wayTags.size(); k++) {
            Set<String> a = wayTags.get(0), b = wayTags.get(k);
            Set<String> hanyaA = new TreeSet<>(a); hanyaA.removeAll(b);
            Set<String> hanyaB = new TreeSet<>(b); hanyaB.removeAll(a);
            String nm = judul[k + 1];
            if (hanyaA.isEmpty() && hanyaB.isEmpty()) catatan.append(nm).append(": jenis garis/area sama persis dengan ").append(judul[1]).append(".\n");
            if (!hanyaA.isEmpty()) catatan.append(nm).append(": tidak ada ").append(hanyaA).append("\n");
            if (!hanyaB.isEmpty()) catatan.append(nm).append(": tambahan ").append(hanyaB).append("\n");
        }
        catatan.append("\nDaftar jenis garis/area (").append(wayTags.get(0).size()).append("):\n").append(String.join(", ", wayTags.get(0)));
        JTextArea ta = new JTextArea(catatan.toString(), 6, 60); ta.setLineWrap(true); ta.setWrapStyleWord(true); ta.setEditable(false);
        JPanel panel = new JPanel(new BorderLayout(0, 8));
        JScrollPane sp = new JScrollPane(t); sp.setPreferredSize(new Dimension(160 + 330 * kolom.size(), rows * 22 + 28));
        panel.add(sp, BorderLayout.CENTER);
        panel.add(new JScrollPane(ta), BorderLayout.SOUTH);
        if (kolom.size() > 1) panel.add(new JLabel("Baris berwarna kuning = berbeda antara peta asli dan hasil."), BorderLayout.NORTH);
        JOptionPane.showMessageDialog(parent, panel, "Info peta " + aktif.getFileName(), JOptionPane.PLAIN_MESSAGE);
    }

    /** Buka jendela preview. files: daftar peta yang bisa dipilih (peta_asli & hasil). */
    static void buka(Component parent, List<Path> files) {
        if (files.isEmpty()) {
            JOptionPane.showMessageDialog(parent, "Belum ada file .map di folder peta_asli atau hasil.", "Preview peta", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        JFrame f = new JFrame("Preview peta");
        if (parent instanceof Frame) f.setIconImages(((Frame) parent).getIconImages());
        JLabel info = new JLabel(" Geser: tarik mouse | Zoom: scroll | Tombol: bandingkan asli vs hasil");
        Viewer v = new Viewer(info);
        JComboBox<String> pilih = new JComboBox<>();
        for (Path p : files) pilih.addItem(p.getParent().getFileName() + "\\" + p.getFileName());
        JLabel ket = new JLabel();
        JButton tukar = new JButton("Bandingkan (asli <-> hasil)");
        JButton infoBtn = new JButton("Info peta");
        JButton plus = new JButton("+"), minus = new JButton("-");
        JTextField cari = new JTextField("Jakarta", 10);
        JButton ke = new JButton("Pergi");
        Map<String, double[]> kota = new LinkedHashMap<>();
        kota.put("jakarta", new double[]{-6.1754, 106.8272}); kota.put("bandung", new double[]{-6.9147, 107.6098});
        kota.put("semarang", new double[]{-6.9667, 110.4167}); kota.put("batang", new double[]{-6.9073, 109.7291});
        kota.put("yogyakarta", new double[]{-7.7956, 110.3695}); kota.put("palembang", new double[]{-2.9761, 104.7754});
        kota.put("bandar lampung", new double[]{-5.4292, 105.2610}); kota.put("bogor", new double[]{-6.5971, 106.8060});
        kota.put("cirebon", new double[]{-6.7320, 108.5523}); kota.put("solo", new double[]{-7.5755, 110.8243});
        kota.put("pangkalpinang", new double[]{-2.1291, 106.1090}); kota.put("tegal", new double[]{-6.8694, 109.1402});

        Runnable bukaPilihan = () -> {
            Path p = files.get(pilih.getSelectedIndex());
            try {
                MapFile m = new MapFile(p);
                ket.setText("  " + (p.getParent().getFileName().toString().equals("hasil") ? "HASIL" : p.getParent().getFileName().toString().equals("hasil-kontur") ? "HASIL+KONTUR" : "ASLI") + "  |  Peta dibuat: " + tgl(m.created)
                        + "  |  " + String.format("%.1f MB", Files.size(p) / 1e6) + "  ");
                v.buka(m, v.map != null);
            } catch (Exception ex) { JOptionPane.showMessageDialog(f, "Tidak bisa membuka " + p.getFileName() + ":\n" + ex.getMessage()); }
        };
        pilih.addActionListener(e -> bukaPilihan.run());
        tukar.addActionListener(e -> {
            int i = pilih.getSelectedIndex(); String nama = files.get(i).getFileName().toString();
            for (int j = 1; j < files.size(); j++) {   // berputar: asli -> hasil -> hasil-kontur -> asli
                int k = (i + j) % files.size();
                if (files.get(k).getFileName().toString().equals(nama)) { pilih.setSelectedIndex(k); return; }
            }
            JOptionPane.showMessageDialog(f, "Tidak ada pasangan " + nama + " di folder lain.");
        });
        infoBtn.addActionListener(e -> tampilkanInfo(f, files, files.get(pilih.getSelectedIndex())));
        plus.addActionListener(e -> v.ubahZoom(1)); minus.addActionListener(e -> v.ubahZoom(-1));
        ActionListener pergi = e -> {
            double[] c = kota.get(cari.getText().trim().toLowerCase());
            if (c == null) {
                // format "lat, lon"
                try { String[] s = cari.getText().split(","); c = new double[]{Double.parseDouble(s[0].trim()), Double.parseDouble(s[1].trim())}; }
                catch (Exception ex) {
                    JOptionPane.showMessageDialog(f, "Ketik nama kota (" + String.join(", ", kota.keySet()) + ")\natau koordinat, contoh: -6.2, 106.8");
                    return;
                }
            }
            v.ke(c[0], c[1], Math.max(v.zoom, 13));
        };
        ke.addActionListener(pergi); cari.addActionListener(pergi);

        JPanel atas = new JPanel(new FlowLayout(FlowLayout.LEFT));
        atas.add(new JLabel("Peta:")); atas.add(pilih); atas.add(tukar); atas.add(infoBtn); atas.add(minus); atas.add(plus);
        atas.add(new JLabel("  Lokasi:")); atas.add(cari); atas.add(ke);
        JPanel bawah = new JPanel(new BorderLayout()); bawah.add(info, BorderLayout.WEST); bawah.add(ket, BorderLayout.EAST);
        f.add(atas, BorderLayout.NORTH); f.add(v, BorderLayout.CENTER); f.add(bawah, BorderLayout.SOUTH);
        f.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        f.addWindowListener(new WindowAdapter() { public void windowClosed(WindowEvent e) { try { if (v.map != null) v.map.close(); } catch (IOException ignored) { } } });
        f.pack(); f.setLocationRelativeTo(parent); f.setVisible(true);
        bukaPilihan.run();
        v.ke(-6.1754, 106.8272, 13);
    }

    // Uji tanpa layar: java MapPreview file.map out.png lat lon zoom
    public static void main(String[] a) throws Exception {
        MapFile m = new MapFile(Paths.get(a[0]));
        int w = 1000, h = 700;
        BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = bi.createGraphics();
        long t0 = System.currentTimeMillis();
        render(g, m, new HashMap<>(), Double.parseDouble(a[2]), Double.parseDouble(a[3]), Double.parseDouble(a[4]), w, h);
        System.out.println("render " + (System.currentTimeMillis() - t0) + " ms");
        javax.imageio.ImageIO.write(bi, "png", new File(a[1]));
    }
}
