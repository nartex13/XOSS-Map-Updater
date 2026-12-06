# XOSS Map Updater

Tool gratis untuk memperbarui peta offline **XOSS NAV / NAV Pro** (format Mapsforge `.map`) dari data **OpenStreetMap** terbaru, tanpa menunggu update resmi dari XOSS.

Tool membaca area, jenis data, dan level zoom langsung dari file peta asli XOSS, lalu membuat ulang peta dengan pengaturan yang sama.

## Kebutuhan
- Windows 10/11 64-bit
- RAM minimal 8 GB, ruang kosong minimal 25 GB di drive tempat folder tool (file sementara disimpan di `tmp\` dan dihapus otomatis)
- Internet (pertama kali unduh ±1,7 GB)

Java, Osmosis, dan mapsforge-map-writer diunduh otomatis ke folder `tools\` (portabel, tidak mengubah sistem).

## Cara pakai
1. Download repo ini (**Code → Download ZIP**), lalu extract.
2. Colok XOSS ke PC, copy file `.map` dari alat ke folder `peta_asli\`.
3. Double-click `XOSS-Map-Updater.bat`, klik **Mulai update** di jendela yang muncul, tunggu sampai **Selesai**. Menutup jendela saat proses berjalan akan meminta konfirmasi dulu.
4. Klik **Preview peta** untuk melihat hasilnya dan membandingkan dengan peta asli (tombol **Bandingkan**). Tombol **Info peta** menampilkan metadata kedua peta berdampingan.
5. Copy file dari folder `hasil\` ke XOSS, timpa file lama.
6. Cek di alat. Kalau bermasalah, kembalikan file dari folder `backup\`.

Opsional: jalankan `Buat-Shortcut-Desktop.bat` untuk membuat shortcut berikon di Desktop.

Detail dan opsi tambahan ada di [`BACA-SAYA.txt`](BACA-SAYA.txt).

## Opsi
| Opsi | Fungsi |
|---|---|
| `--ram 4g` | Kurangi pemakaian RAM |
| `--max-umur 0` | Paksa unduh data OSM terbaru |
| `--pbf-url URL` | Ganti sumber data (default: Indonesia dari Geofabrik) |
| `--dry-run` | Cek saja tanpa unduh/generate |
| `--cli` | Jalan di CMD tanpa jendela aplikasi |

## Catatan
- Bukan tool resmi XOSS. Selalu simpan backup peta asli.
- Level zoom munculnya jalan kecil berupa perkiraan, tampilan bisa sedikit beda dari peta resmi.
- Data peta © kontributor OpenStreetMap, lisensi ODbL.

## Sumber bahan
- Java: [Eclipse Temurin](https://adoptium.net)
- [Osmosis](https://github.com/openstreetmap/osmosis)
- [Mapsforge map-writer](https://github.com/mapsforge/mapsforge)
- Data OSM: [Geofabrik](https://download.geofabrik.de)

## Build ulang dari source
`XossMapUpdater.jar` adalah hasil compile `XossMapUpdater.java` `MapPreview.java`, dan `TagOrderFix.java` (+ ikon di `icons/`):
```
javac --release 17 -d build XossMapUpdater.java MapPreview.java TagOrderFix.java
cp -r icons build/
jar cfe XossMapUpdater.jar XossMapUpdater -C build .
```

## Lisensi
MIT
