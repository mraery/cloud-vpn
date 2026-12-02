# Cloud VPN v2.0

Android için WireGuard + Cloudflare WARP tabanlı, çoklu port failover ve otomatik kişisel anahtar kayıtlı VPN uygulaması.

## Özellikler
- **Otomatik Kişisel WARP Anahtarı:** Cihazda taze Curve25519 anahtarı üretip Cloudflare WARP API'sine otomatik kaydeder.
- **Çoklu Port Failover + Gerçek El Sıkışma Doğrulaması:** `UDP 500`, `4500`, `2408`, `1701`, `854` ve farklı Cloudflare IP'lerini sırayla deneyerek gerçekten `RX > 0` trafik akışı olan sunucuya bağlanır.
- **IPv4-Only Varsayılan + PersistentKeepalive (25s):** IPv6 kaynaklı bağlantı kilitlenmelerini ve NAT kopmalarını önler (isteğe bağlı IPv6 açılabilir).
- **Özel WireGuard `.conf` Desteği:** Kendi sunucunun veya başka bir WireGuard yapılandırmasını yapıştırıp kullanabilirsin.
- **Canlı Bağlantı Testi:** IP, konum, WARP durumu ve ping süresini tek dokunuşla doğrular.
- **Android 15 (`targetSdk 35`) Uyumlu.**

## Derleme
```bash
./gradlew assembleDebug
```
APK çıktısı: `app/build/outputs/apk/debug/app-debug.apk`
