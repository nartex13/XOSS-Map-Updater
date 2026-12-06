"""Buat garis kontur dari file ketinggian SRTM (.hgt / .hgt.gz) untuk area kecil.

Pemakaian:
  python kontur.py S08E110.hgt.gz kontur.txt --bbox -7.82,110.22,-7.72,110.33 --interval 10
  python kontur.py --uji kontur.txt --bbox ...      (DEM buatan untuk uji)

Keluaran: satu garis per baris: "<ketinggian> lat,lon lat,lon ..."
"""
import argparse, gzip, math, os, re
import numpy as np
from skimage import measure


def baca_hgt(path):
    data = gzip.open(path).read() if path.endswith(".gz") else open(path, "rb").read()
    n = int(round(math.sqrt(len(data) / 2)))
    if n * n * 2 != len(data):
        raise SystemExit("Ukuran file .hgt tidak dikenal")
    dem = np.frombuffer(data, dtype=">i2").reshape(n, n).astype(np.float32)
    m = re.search(r"([NS])(\d\d)([EW])(\d\d\d)", os.path.basename(path).upper())
    lat0 = int(m.group(2)) * (1 if m.group(1) == "N" else -1)   # sudut barat daya
    lon0 = int(m.group(4)) * (1 if m.group(3) == "E" else -1)
    dem[dem < -1000] = np.nan                                     # void
    # baris 0 = utara (lat0+1), kolom 0 = barat (lon0)
    return dem, lat0 + 1, lon0, 1.0 / (n - 1)


def dem_uji(bbox):
    s, w, n, e = bbox
    step = 1 / 3600
    lats = np.arange(n, s - step, -step)
    lons = np.arange(w, e + step, step)
    LO, LA = np.meshgrid(lons, lats)
    z = 90 + 60 * np.exp(-(((LA + 7.765) / 0.02) ** 2 + ((LO - 110.27) / 0.025) ** 2)) + 400 * (LA - s)
    return z.astype(np.float32), n, w, step


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("hgt", nargs="?")
    ap.add_argument("out")
    ap.add_argument("--bbox", required=True, help="selatan,barat,utara,timur")
    ap.add_argument("--interval", type=float, default=10)
    ap.add_argument("--uji", action="store_true")
    ap.add_argument("--halus", type=int, default=2, help="berapa kali penghalusan 3x3 (kurangi noise di daerah datar)")
    ap.add_argument("--min-panjang", type=float, default=300, help="buang garis lebih pendek dari ini (meter)")
    a = ap.parse_args()
    bbox = [float(x) for x in a.bbox.split(",")]
    s, w, n, e = bbox
    if a.uji:
        dem, top, left, step = dem_uji(bbox)
    else:
        dem, top, left, step = baca_hgt(a.hgt)
    # potong ke bbox (+ sedikit tepi)
    r0 = max(0, int((top - n) / step) - 2); r1 = min(dem.shape[0], int((top - s) / step) + 3)
    c0 = max(0, int((w - left) / step) - 2); c1 = min(dem.shape[1], int((e - left) / step) + 3)
    sub = dem[r0:r1, c0:c1]
    if np.isnan(sub).any():
        sub = np.where(np.isnan(sub), np.nanmean(sub), sub)
    # haluskan sedikit (rata-rata 3x3) supaya garis tidak bergerigi
    for _ in range(a.halus):
        pad = np.pad(sub, 1, mode="edge")
        sub = sum(pad[i:i + sub.shape[0], j:j + sub.shape[1]] for i in range(3) for j in range(3)) / 9.0
    lo, hi = float(np.min(sub)), float(np.max(sub))
    levels = np.arange(math.ceil(lo / a.interval) * a.interval, hi, a.interval)
    jumlah = 0
    with open(a.out, "w") as f:
        for lv in levels:
            for c in measure.find_contours(sub, lv):
                c = measure.approximate_polygon(c, tolerance=0.6)
                if len(c) < 3:
                    continue
                # panjang garis (meter) untuk membuang potongan kecil akibat noise
                m_per_px = step * 111320
                panjang = float(np.sum(np.hypot(np.diff(c[:, 0]), np.diff(c[:, 1] * math.cos(math.radians(top)))))) * m_per_px
                if panjang < a.min_panjang:
                    continue
                pts = []
                for row, col in c:
                    lat = top - (r0 + row) * step
                    lon = left + (c0 + col) * step
                    pts.append(f"{lat:.6f},{lon:.6f}")
                f.write(f"{int(lv)} " + " ".join(pts) + "\n")
                jumlah += 1
    print(f"Ketinggian {lo:.0f}-{hi:.0f} m, {len(levels)} level, {jumlah} garis -> {a.out}")


if __name__ == "__main__":
    main()
