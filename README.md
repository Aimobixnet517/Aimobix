# Aimobix — v1.0.0 (Draft)

<p align="center">
  <strong>اپلیکیشن VPN اندرویدی ساده، متفاوت و فوق‌العاده روان با هسته رسمی Lantern</strong><br/>
  <em>Minimalist, smooth, animated Android VPN powered by the official Lantern engine (Draft v1.0.0)</em>
</p>

## ویژگی‌های نسخه ۱.۰.۰ (پیش‌نویس / Draft)
- **طراحی مشکی/کهربایی اختصاصی و فوق‌العاده ساده:** بدون شلوغی، کاملاً مبتنی بر وکتور و فریم‌ریت بالا (60/120fps) با فیزیک فنری نرم.
- **آیکون، انیمیشن ورود و دکمه اتصال کاملاً وکتوری (`A`):**
  - بازآفرینی دقیق فرم و گرادیانت لوگوی `A` به‌صورت Pure Vector (بدون عکس پروفایل یا تصویر خام).
  - انیمیشن ورود (Splash) با ترسیم خطی (`PathMeasure`) و امواج نوری کهربایی.
  - دکمه اتصال دقیقاً به شکل `A` با هاله نوری، حلقه‌های چرخان در حال اتصال و بازخورد لمسی.
- **نوار زیر صفحه دایره‌ای و گرد (Floating Circular Dock):** شامل **خانه**، دکمه مرکزی **`A`** و **تنظیمات**.
- **نوار خطی متودها از سمت چپ به پایین (LTR Ribbon):** با لمس دکمه مرکزی `A`، لیست متودها به‌صورت خطی از **سمت چپ** باز شده و نواری به پایین می‌رود.
  - اولین متود متصل‌شده: **Lantern (لنترن)** بر پایه هسته رسمی `getlantern/lantern` (Radiance / sing-box).
  - معماری ماژولار (`VpnMethodEngine` / `MethodRegistry`) برای افزودن بسیار آسان متودهای بعدی.
- **تب دایره‌ای نمایش IP در صفحه اصلی:**
  - نمایش لحظه‌ای IP عمومی + کد کشور + تأخیر (latency).
  - به‌روزرسانی خودکار **بلافاصله** پس از اتصال یا قطع VPN.
  - امکان لمس روی تب برای رفرش دستی همراه با انیمیشن چرخش و لودینگ.
- **موتور Lantern با همگام‌سازی و بیلد روزانه (Play-Protect-Safe):**
  - بررسی ۲۴ ساعته متادیتای رسمی Lantern از گیت‌هاب (فقط JSON روی HTTPS با تأیید `SHA-256`، بدون دانلود کد اجرایی مشکوک در زمان اجرا).
  - ورک‌فلوی روزانه GitHub Actions (`04:00 UTC`) که آخرین سورس `getlantern/lantern` را به `liblantern.aar` کامپایل کرده و نسخه **Draft** (`v1.0.0-draft`) همراه با `SHA256SUMS.txt` می‌سازد.
- **سخت‌سازی شده برای Google Play Protect:** پکیج‌نیم اختصاصی `io.aimobix.vpn`، `targetSdk = 36`، بدون مجوزهای حساس (SMS، Accessibility، Notification Listener، `QUERY_ALL_PACKAGES`، `REQUEST_INSTALL_PACKAGES`) و راهنمای کامل امضا و تأیید در `docs/PLAY_PROTECT_AND_SIGNING.md`.
- **دوزبانه (فارسی RTL / انگلیسی LTR)** با سوییچ لحظه‌ای در تنظیمات.

## ساختار پروژه
- `app/src/main/` — رابط کاربری Jetpack Compose، انیمیشن‌ها، `AimobixVpnService`، `PublicIpService`، `EngineUpdateWorker`، آیکون‌های وکتوری و ریسورس‌ها.
- `app/src/lanternFull/` — پل مستقیم به `lantern.io.mobile.Mobile` و `lantern.io.libbox.*` (وقتی `app/libs/liblantern.aar` ساخته شده باشد به‌صورت خودکار فعال می‌شود).
- `app/src/lanternPreview/` — حالت شفافِ بدون شبیه‌سازی دروغین (اگر `liblantern.aar` هنوز محلی بیلد نشده باشد، پیام دقیق راهنمای بیلد نمایش می‌دهد).
- `engine/lantern-manifest.json` — اسنپ‌شات متادیتای رسمی Lantern که هر روز توسط CI همگام‌سازی می‌شود.
- `scripts/build-lantern-aar.sh` — اسکریپت ساخت `liblantern.aar` با فلگ‌های هم‌راستایی 16KB برای اندروید ۱۵+.
- `scripts/sync-lantern-manifest.py` — همگام‌سازی متادیتای روزانه Lantern با هش `SHA-256`.
- `scripts/generate-launcher-icons.py` — تولید آیکون‌های PNG باکیفیت از روی وکتور اصلی `A`.
- `.github/workflows/daily-lantern-build.yml` — بیلد روزانه و انتشار Draft Release (`v1.0.0-draft`).
- `preview/index.html` — پیش‌نمایش تعاملی UI و انیمیشن‌ها در مرورگر (صرفاً پروتوتایپ بصری اپ اندروید).

## ساخت محلی (Local Build)
```bash
# ۱. (اختیاری برای اتصال واقعی VPN) ساخت هسته Lantern:
./scripts/build-lantern-aar.sh

# ۲. بیلد نسخه Debug یا Release:
./gradlew assembleDebug
# یا با Gradle نصب‌شده روی سیستم:
gradle assembleDebug
```
> برای امضای رسمی Release و تنظیم GitHub Secrets، فایل `docs/PLAY_PROTECT_AND_SIGNING.md` را ببینید.

## منابع و حق نشر
- `NOTICE` — اعتبار اصلی **Aimobix** (باید در تمام نسخه‌ها حفظ شود).
- `THIRD_PARTY_NOTICES.md` — جزئیات مجوزها و منابع `getlantern/lantern` (GPLv3) و الهام معماری از `mlmvpn/mlmvpn_android` (GPLv3).
