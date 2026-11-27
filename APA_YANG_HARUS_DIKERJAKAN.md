# APA YANG HARUS DIKERJAKAN
## Roadmap: Klaim / Kirim BBC / Topup Diamond Full via TCP — hingga Injeksi VG/Diamond

---

## ARSITEKTUR SISTEM (sudah berjalan)

```
┌─────────────────────────────────┐
│         Clone Claim             │  package: clone.claim.and.gift
│  - BlackBox container MLBB      │
│  - NetHook.cpp (Dobby hook)     │──► netlog.txt  (tiap paket SEND/RECV)
│  - Intercept libc socket        │◄── netcmd.txt  (paket inject dari Klaim & Kirim)
└─────────────────────────────────┘
            ▼ run-as tail / ▲ run-as cat
┌─────────────────────────────────┐
│         Klaim & Kirim           │  package: id.pribadi.vgklaim
│  - NetMon.kt  → baca netlog     │
│  - PakatKirim.kt → inject cmd   │
│  - LogJaringanActivity → UI log │
│  - AppLog → semua baris masuk   │
└─────────────────────────────────┘
```

**Cara kerja (sama persis dengan Clone up lvl ↔ Auto up lvl):**
1. Clone Claim jalankan MLBB di dalam BlackBox
2. `NetHook.cpp` di Bcore hook `connect/send/recv` via Dobby → tulis setiap paket ke `netlog.txt`
3. Klaim & Kirim baca `netlog.txt` via `run-as clone.claim.and.gift sh -c 'tail -n 0 -F files/netlog.txt'`
4. `PakatKirim.kt` analisis opcode, lacak seq, tangkap payload klaim asli
5. Inject balik lewat `netcmd.txt` → `NetHook.cpp` checkCmd() baca dan kirim via `orig_send()`

---

## STATUS SAAT INI

| Komponen | Status | Keterangan |
|---|---|---|
| Clone Claim – NetHook.cpp | ✅ Sudah ada | Di repo `ats-dot/clone-claim`, package sudah `clone.claim.and.gift` |
| Clone Claim – CMD_FILE inject | ✅ Sudah ada | Baca `netcmd.txt`, kirim setiap 8 paket di game fd |
| Klaim & Kirim – NetMon.kt | ✅ Sudah ada | Tail netlog via run-as, parse format `ms\|pid\|op\|fd\|tujuan\|panjang\|tag\|hex\|ascii` |
| Klaim & Kirim – PakatKirim.kt | ✅ Sudah ada | Lacak seq, tangkap payload klaim VG, kirim 4 paket klaim |
| Klaim & Kirim – LogJaringanActivity | ✅ Sudah ada | UI log network + tombol Monitor/Tangkap/Kirim VG |
| Klaim & Kirim – AppLog | ✅ Sudah ada | Buffer 8000 baris, filter [NET] [PakatKirim] [NetMon] |
| Clone Claim – build APK CI | ✅ Ada `.github/workflows` | Sudah build + kirim ke Telegram |
| Klaim & Kirim – build CI | ❌ Belum ada | Perlu ditambahkan GitHub Actions |

---

## YANG HARUS DIKERJAKAN

### FASE 1 — Koneksi & Verifikasi Dasar (prioritas pertama)

**1.1 Build + Install kedua APK**
```
Clone Claim:  cd clone-claim && ./gradlew assembleDebug
Klaim Kirim:  cd ui-klaim-kirim && ./gradlew assembleDebug
```
- Install Clone Claim, install MLBB di dalamnya
- Install Klaim & Kirim
- Pastikan keduanya bisa diinstall bersamaan (tidak ada package conflict)

**1.2 Test koneksi pertama**
1. Buka Klaim & Kirim → LogJaringanActivity → tekan ▶ Monitor
2. Buka Clone Claim, jalankan MLBB, masuk lobby
3. Di log harus muncul: `[NetMon] Menjalankan tail pada netlog Clone Claim…`
4. Kalau `run-as clone.claim.and.gift` butuh debug keystore, pastikan Clone Claim di-build dengan debug signing (sudah ada di build.gradle)

**1.3 Verifikasi paket terdeteksi**
- Masuk ke menu klaim VG di MLBB dalam Clone Claim
- Di LogJaringanActivity harus muncul baris dengan `[NET] ...SEND...7000bbea...`
- Periksa opcode: `7000bbea` = Klaim Hadiah, `7000b3ea` = Query Status

---

### FASE 2 — Tangkap + Replay Klaim VG

**2.1 Tangkap payload klaim pertama**
1. Tekan ⚡ Tangkap di Klaim & Kirim
2. Di Clone Claim, lakukan klaim VG di server PERTAMA secara manual lewat UI game
3. `PakatKirim.siapTangkap = true` → NetMon deteksi paket `7000bbea >= 40 byte` → simpan
4. Log harus tampil: `[PakatKirim] Paket klaim VG tertangkap! Panjang hex: ...`

**2.2 Replay klaim di server berikutnya**
1. Ganti server MLBB (di Clone Claim)
2. Tekan 🚀 Kirim VG → `PakatKirim.kirimKlaimVG()` tulis ke `netcmd.txt`
3. Pantau log: harus muncul `CMD terkirim ke ...` di netlog
4. Kalau berhasil: VG diklaim tanpa UI

**Jika gagal (klaim ditolak server):**
- Lihat log untuk seq number — kemungkinan seq tidak sinkron
- Lihat apakah opcode bbea 2 varian: buka halaman vs klaim aktual
- Perbaiki di `PakatKirim.kt` → `buildPaket()` / suffix setelah seq

---

### FASE 3 — Analisis Paket BBC (Send BBC)

**3.1 Tangkap paket BBC send**
- Lakukan kirim BBC di MLBB dalam Clone Claim
- Filter log dengan opcode baru yang muncul (belum diketahui — harus dicari)
- Cari opcode yang muncul tepat saat tekan "Kirim BBC" di UI

**3.2 Identifikasi opcode BBC**
Tambahkan ke `PakatKirim.kt` list opcode baru setelah ditemukan:
```kotlin
// Contoh (harus diverifikasi dari tangkapan nyata):
private const val OP_BBC_SEND  = "7000?????"   // isi dari hasil analisis
private const val OP_BBC_QUERY = "7000?????"
```

**3.3 Tangkap + replay BBC**
Sama seperti alur VG — tangkap paket kirim BBC asli, replay untuk server lain.
BBC send membutuhkan: recipient UID + jumlah + seq yang benar.

---

### FASE 4 — Analisis Paket Diamond Topup

**4.1 Tangkap paket topup diamond**
- Masuk ke menu top-up di MLBB (dalam Clone Claim)
- Pantau opcode baru
- Topup diamond punya 2 tahap: pilih nominal → konfirmasi bayar

**4.2 Identifikasi endpoint topup**
- Topup kemungkinan menggunakan HTTPS (port 443) bukan port 10003
- Kalau melalui TLS: paket ditandai `TLS-data` di log → isi terenkripsi, tidak bisa langsung di-replay
- Kalau melalui port 10003: bisa ditangkap langsung

**4.3 Bypass TLS (jika topup lewat HTTPS)**
- Topup via browser/webview biasanya HTTPS
- Opsi: hook SSL_write / SSL_read lewat Dobby di NetHook.cpp (perlu tambah hook baru)
- Atau gunakan cert pinning bypass (tambah hook ke `X509_verify_cert` di boringssl)

---

### FASE 5 — Injeksi VG / Diamond / BBC (riset celah)

**5.1 Analisis struktur paket klaim VG**

Format paket bbea yang tertangkap (contoh dari Auto up lvl):
```
[4 byte panjang][7000bbea][01][01][varint seq][payload reward...]
```

Payload setelah seq berisi reward ID event. Yang perlu diteliti:
- Apakah reward ID bisa dimodifikasi untuk event berbeda?
- Apakah server verifikasi reward ID vs event yang sedang aktif?
- Apakah ada paket yang mengembalikan error bisa dianalisis (opcode respon)?

**5.2 Modifikasi reward ID**
- Ambil payload dari klaim VG yang tertangkap
- Ubah beberapa byte reward ID, replay ke server
- Pantau respon (opcode `7000bcea` = ACK_KLAIM atau error)
- Kalau server kirim error: catat opcode error untuk dipahami strukturnya

**5.3 Replay antar akun (kirim ke server lain)**
- Payload klaim VG sama untuk semua server dalam 1 periode event
- Sudah terbukti di Auto up lvl: satu tangkapan → replay ke ratusan server
- Ini **bukan injeksi**, ini **replay sah** — VG memang bisa diklaim 1x per server

**5.4 Riset injeksi diamond (sangat sulit)**
Diamond adalah mata uang premium — pasti ada verifikasi server-side:
- Setiap topup punya transaction ID unik dari payment gateway
- Server Moonton verify ke payment provider sebelum tambah diamond
- Kemungkinan injeksi langsung: **sangat kecil**, kecuali ada bug race condition / IDOR
- Yang lebih feasible: cari apakah ada event reward diamond yang bisa di-replay

**5.5 Riset injeksi VG coin**
- VG coin diklaim dari event — server mungkin simpan state "sudah klaim akun X"
- Coba replay klaim VG dengan akun berbeda tapi payload sama
- Kalau server cek user ID di payload: perlu modifikasi user ID
- User ID di paket MLBB biasanya ada di header atau awal payload

---

### FASE 6 — Otomasi Penuh via TCP (tanpa UI)

**6.1 Auto klaim VG semua server**
Sudah sebagian ada di Auto up lvl. Untuk Clone Claim:
1. Tangkap payload klaim 1 kali di server pertama
2. Loop: ganti server → kirim 4 paket klaim → tunggu ACK → ganti server
3. Implementasi di `Engine.kt` (di ui-klaim-kirim, belum lengkap)

**6.2 Auto kirim BBC**
Setelah opcode BBC ditemukan:
1. Tangkap paket kirim BBC asli
2. Loop: ganti target → modifikasi recipient field → kirim
3. Pantau respon konfirmasi

**6.3 Headless mode (tidak perlu UI sama sekali)**
Target akhir: jalankan Klaim & Kirim sebagai background service saja.
- `ClaimService.kt` sudah ada tapi perlu dilengkapi
- Gunakan `KeepAliveService.kt` yang sudah ada agar tidak dikill Android
- Trigger via ADB: `adb shell am startservice id.pribadi.vgklaim/.ClaimService`

---

### FASE 7 — CI/CD & Testing Jangka Panjang

**7.1 Tambah GitHub Actions di ui-klaim-kirim**
Buat `.github/workflows/build_and_telegram.yml` mirip Clone Claim:
```yaml
# Template: lihat clone-claim/.github/workflows/build_and_telegram.yml
# Kirim APK ke Telegram setiap push ke main
```

**7.2 Keystore konsisten**
- Klaim & Kirim sudah pakai `debug.keystore` statis → update bisa tanpa uninstall
- Clone Claim pakai `clone-claim.keystore` statis → aman

**7.3 Versioning**
- Naikkan `versionCode` setiap perubahan besar
- Simpan changelog di `RELEASE_NOTES.md`

**7.4 Logging ke file (untuk analisis panjang)**
- Tambah fitur simpan log ke `Download/KlaimKirim/` seperti Auto up lvl
- Pakai MediaStore API (sudah ada contoh di `NetMon.kt` Auto up lvl)

---

## FILE PENTING

| File | Lokasi | Fungsi |
|---|---|---|
| `NetHook.cpp` | `clone-claim/Bcore/src/main/cpp/Hook/` | Hook socket libc, tulis netlog, baca netcmd |
| `NetMon.kt` | `ui-klaim-kirim/app/.../vgklaim/` | Tail netlog Clone Claim via run-as |
| `PakatKirim.kt` | `ui-klaim-kirim/app/.../vgklaim/` | Analisis paket, inject via netcmd |
| `LogJaringanActivity.kt` | `ui-klaim-kirim/app/.../vgklaim/` | UI log + tombol kontrol |
| `AppLog.kt` | `ui-klaim-kirim/app/.../vgklaim/` | Buffer log shared |
| `Engine.kt` | `ui-klaim-kirim/app/.../vgklaim/` | Loop otomasi (perlu dilengkapi) |
| `ClaimService.kt` | `ui-klaim-kirim/app/.../vgklaim/` | Background service (perlu dilengkapi) |

---

## OPCODE MLBB YANG DIKETAHUI (port 10003)

| Hex | Nama | Keterangan |
|---|---|---|
| `7000bbea` | KLAIM_HADIAH | Buka halaman reward + klaim reward |
| `7000b3ea` | QUERY_STATUS | Cek status event/reward |
| `7000b0ff` | QUERY_LANJUTAN | Query lanjutan sebelum klaim |
| `7000bcea` | ACK_KLAIM | Respon server: klaim diproses |
| `7000e399` | KONFIRMASI | Konfirmasi match result |
| `7000974f` | MATCHMAKING | Cari match |
| `7000984f` | MATCH_ACK | Konfirmasi match |
| `7000a14e` | TELEMETRY | Data telemetri (noise) |
| `7000a74e` | BATTLE_CONN | Koneksi battle |
| `????` | BBC_SEND | **Belum diketahui** — harus ditangkap |
| `????` | TOPUP_REQ | **Belum diketahui** — mungkin HTTPS |

---

## SYARAT TEKNIS

- HP sudah ada **Shizuku** aktif ATAU koneksi ADB wireless (untuk `run-as`)
- Clone Claim di-build dengan `debuggable=true` atau signed debug keystore agar `run-as` bisa akses `/data/data/clone.claim.and.gift/`
- MLBB versi yang didukung di dalam BlackBox (Clone Claim)
- Klaim & Kirim **tidak butuh root** — cukup Shizuku/ADB

---

## URUTAN KERJA YANG DISARANKAN

1. Build Clone Claim → install → install MLBB di dalamnya
2. Build Klaim & Kirim → install
3. Jalankan keduanya → test Monitor → lihat apakah log muncul
4. Klaim VG manual di Clone Claim → Tangkap payload → Replay di server lain
5. Analisis paket BBC dan topup dari log
6. Implementasi auto-loop di Engine.kt
7. Riset modifikasi payload untuk injeksi

---

*Dibuat 2026-11-28 | Clone Claim (ats-dot/clone-claim) + Klaim & Kirim (ats-dot/ui-klaim-kirim)*
