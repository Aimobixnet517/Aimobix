# راهنمای کاهش هشدارهای Google Play Protect و امضای نسخه Release در Aimobix

## ۱. اقدامات انجام‌شده در کد Aimobix (به‌صورت پیش‌فرض)
- **پکیج‌نیم اختصاصی و دائمی:** `io.aimobix.vpn` (هرگز `com.example.*` نیست و نباید بین نسخه‌ها تغییر کند).
- **هدف API به‌روز:** `targetSdk = 36` و `compileSdk = 36` (حداکثر ۱ نسخه فاصله از Android 17 / API 37 تا هشدار قدیمی بودن اپ فعال نشود).
- **حداقل مجوزهای ممکن:** فقط `INTERNET`، `ACCESS_NETWORK_STATE`، `CHANGE_NETWORK_STATE`، `FOREGROUND_SERVICE`، `FOREGROUND_SERVICE_SYSTEM_EXEMPTED` و `POST_NOTIFICATIONS`.
  - **بدون** `READ_SMS` / `RECEIVE_SMS`
  - **بدون** `BIND_ACCESSIBILITY_SERVICE`
  - **بدون** `BIND_NOTIFICATION_LISTENER_SERVICE`
  - **بدون** `QUERY_ALL_PACKAGES`
  - **بدون** `REQUEST_INSTALL_PACKAGES` (لینک صفحه Release در مرورگر باز می‌شود)
  - **بدون** `excludeFromRecents="true"` و **بدون** کتابخانه تبلیغات/آنالیتیکس
- **امنیت شبکه:** `usesCleartextTraffic="false"` و `network_security_config.xml` کاملاً HTTPS.
- **آپدیت روزانه امن:** برنامه هیچ فایل اجرایی/باینری یا کد دینامیک را در زمان اجرا دانلود و اجرا نمی‌کند؛ فقط متادیتای JSON با چک‌سام SHA-256 بررسی می‌شود و باینری تازه از طریق GitHub Actions روزانه در صفحه Release رسمی قرار می‌گیرد.
- **عدم استفاده از debug.keystore برای Release:** اگر کلید اصلی تنظیم نشده باشد، نسخه Release بدون امضای debug ساخته می‌شود.
- **هم‌راستایی ۱۶ کیلوبایتی:** تمام کتابخانه‌های بومی (`libgojni.so`) با فلگ `max-page-size=16384` ساخته می‌شوند.

## ۲. ساخت یک کلید امضای اختصاصی ثابت (فقط یک‌بار)
```bash
keytool -genkeypair -v -keystore aimobix-release.jks -keyalg RSA -keysize 4096 \
  -validity 10000 -alias aimobix -dname "CN=Aimobix, O=Aimobix, C=DE"
```
> **هشدار:** فایل `aimobix-release.jks` و رمزهایش را **هرگز** داخل Git قرار ندهید و حتماً یک نسخه پشتیبان امن از آن نگه دارید.

برای امضای خودکار در GitHub Actions (`Daily Lantern Engine Sync`):
1. فایل `aimobix-release.jks` را به Base64 تبدیل کنید:
   ```bash
   base64 -w 0 aimobix-release.jks
   ```
2. در مخزن GitHub → **Settings → Secrets and variables → Actions** این ۴ Secret را اضافه کنید (پیشوند `ANDROID_` یا `AIMOBIX_` هر دو توسط Workflow پشتیبانی می‌شوند؛ پیشوند `ANDROID_` در اولویت است):
   - `ANDROID_KEYSTORE_BASE64` (یا `AIMOBIX_KEYSTORE_BASE64`)
   - `ANDROID_KEYSTORE_PASSWORD` (یا `AIMOBIX_KEYSTORE_PASSWORD`)
   - `ANDROID_KEY_ALIAS` (یا `AIMOBIX_KEY_ALIAS`)
   - `ANDROID_KEY_PASSWORD` (یا `AIMOBIX_KEY_PASSWORD`)

برای بیلد محلی، فایل `keystore.properties.example` را به `keystore.properties` کپی کرده و مقادیر را وارد کنید (در `.gitignore` محافظت شده است).

## ۳. ثبت هویت توسعه‌دهنده و اعتراض به False Positive در Play Protect
1. **Android Developer Verification (الزامی برای ۲۰۲۶–۲۰۲۷):**
   از طریق **Android Developer Console** (برای انتشار خارج از Google Play) هویت خودتان را تأیید و `io.aimobix.vpn` را همراه با اثرانگشت `SHA-256` کلید امضا ثبت کنید. (حساب رایگان محدود برای تست روی تعداد محدود دستگاه هم وجود دارد.)
2. **Play Protect Appeal (فقط در صورت بلاک قرمز / False Positive):**
   اگر پس از انتشار با کلید ثابت، Play Protect پیام «Harmful app blocked» داد:
   - مقدار SHA-256 فایل APK را از `SHA256SUMS.txt` داخل Release بردارید.
   - از فرم رسمی اعتراض Google Play Protect (`https://support.google.com/googleplay/android-developer/contact/protectappeals`) درخواست بررسی ثبت کنید و توضیح دهید برنامه یک کلاینت VPN متن‌باز با هسته Lantern است و دسترسی حساسی ندارد.
   - توجه: پیام خنثی «Send app for security check» برای فایل‌های کاملاً تازه طبیعی است و با اسکن و نصب تدریجی کاربران رفع می‌شود.

---

# English Summary

- Package ID: `io.aimobix.vpn` (permanent — never change after shipping).
- Permissions: strictly minimal VPN foreground permissions only; HTTPS-only; no runtime native binary execution; no in-app APK self-installer (`REQUEST_INSTALL_PACKAGES`).
- Sign every release with one persistent private keystore configured via `keystore.properties` locally or GitHub Actions secrets (`AIMOBIX_KEYSTORE_BASE64`, `AIMOBIX_KEYSTORE_PASSWORD`, `AIMOBIX_KEY_ALIAS`, `AIMOBIX_KEY_PASSWORD`).
- Every daily draft release emits `SHA256SUMS.txt` for integrity checks and Play Protect appeal submissions.
- Register `io.aimobix.vpn` + certificate SHA-256 in the Android Developer Console as Google expands Android Developer Verification globally into 2027.
