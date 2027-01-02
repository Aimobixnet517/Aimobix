# Aimobix FAQ / پرسش‌های پرتکرار

## English

### Which APK should I download?

- **Aimobix-arm64-v8a.apk** — most phones made since about 2017.
- **Aimobix-armeabi-v7a.apk** — older 32-bit devices.
- **Aimobix-universal.apk** — works on both, but is a much larger download.

If you are not sure, try the arm64 build first. Android 7.0 or later is required.

### A method does not connect. What should I try first?

Availability differs a lot between networks and regions, so a method that
works on one network may be blocked on another:

1. Try a different server in the same method.
2. Switch to another connection method (Lantern, Proton VPN, Mozilla VPN).
3. Try a different network (for example mobile data instead of Wi-Fi) to
   check whether the network itself is blocking the connection.
4. Check that your device date and time are set automatically — VPN
   connections can fail when the clock is wrong.
5. If the method needs an account (Proton or Mozilla), make sure you are
   signed in and your subscription/usage allows connecting.

### The VPN connects, but some apps still do not work

- Check the split-tunneling settings: apps you excluded bypass the VPN.
- Try changing the DNS setting, if the method you use supports it.
- Switch server or method; some services block known VPN addresses.

### Is Aimobix free?

The app is free to download from this repository's Releases page. Some
connection methods require a compatible account or subscription from their
provider, and their terms apply.

### Is my traffic private?

Your traffic goes through the connection method and provider you choose, so
review that provider's privacy policy as well. Never share your account
password, tokens, or private keys in an issue, screenshot, or log.

### How do I report a bug well?

Open an issue and include the Aimobix version, Android version, device
model, the method and server you tried, what you expected, what happened,
and steps to reproduce. A log export helps a lot — but review and redact it
first, because logs can contain sensitive details.

### Where should I download Aimobix from?

Only from this repository's
[Releases page](https://github.com/Aimobixnet517/Aimobix/releases).
Do not install copies from unknown sources.

---

## فارسی

### کدام فایل APK را دانلود کنم؟

- **Aimobix-arm64-v8a.apk** — بیشتر گوشی‌های حدود سال ۲۰۱۷ به بعد.
- **Aimobix-armeabi-v7a.apk** — دستگاه‌های قدیمی‌تر ۳۲ بیتی.
- **Aimobix-universal.apk** — روی هر دو کار می‌کند، ولی حجم دانلودش خیلی بیشتر است.

اگر مطمئن نیستید، اول نسخهٔ arm64 را امتحان کنید. اندروید ۷ یا بالاتر لازم است.

### یک متود وصل نمی‌شود؛ اول چه کار کنم؟

دسترسی بین شبکه‌ها و منطقه‌ها خیلی متفاوت است؛ متودی که روی یک شبکه کار
می‌کند ممکن است روی شبکهٔ دیگری مسدود باشد:

۱. سرور دیگری در همان متود را امتحان کنید.
۲. به متود دیگری بروید (Lantern، Proton VPN یا Mozilla VPN).
۳. شبکهٔ دیگری را امتحان کنید (مثلاً اینترنت موبایل به‌جای وای‌فای) تا
   معلوم شود خود شبکه اتصال را مسدود کرده یا نه.
۴. مطمئن شوید تاریخ و ساعت دستگاه روی حالت خودکار است؛ ساعت اشتباه می‌تواند
   اتصال VPN را خراب کند.
۵. اگر متود به حساب نیاز دارد (Proton یا Mozilla)، مطمئن شوید وارد حساب
   شده‌اید و اشتراک یا سهمیهٔ مصرفتان اجازهٔ اتصال می‌دهد.

### VPN وصل است ولی بعضی برنامه‌ها کار نمی‌کنند

- تنظیمات split tunneling را بررسی کنید؛ برنامه‌هایی که کنار گذاشته‌اید از
  VPN عبور نمی‌کنند.
- اگر متود شما پشتیبانی می‌کند، تنظیم DNS را تغییر دهید.
- سرور یا متود را عوض کنید؛ بعضی سرویس‌ها آدرس‌های شناخته‌شدهٔ VPN را
  مسدود می‌کنند.

### Aimobix رایگان است؟

دانلود برنامه از صفحهٔ Releases همین مخزن رایگان است. بعضی متودها به حساب
یا اشتراک سازگار از ارائه‌دهندهٔ خودشان نیاز دارند و شرایط همان ارائه‌دهنده
اعمال می‌شود.

### ترافیک من خصوصی می‌ماند؟

ترافیک شما از طریق متود و ارائه‌دهنده‌ای که انتخاب می‌کنید عبور می‌کند؛
سیاست حریم خصوصی همان ارائه‌دهنده را هم بررسی کنید. رمز حساب، توکن یا کلید
خصوصی خود را هرگز در ایشو، اسکرین‌شات یا گزارش به اشتراک نگذارید.

### چطور یک خطا را خوب گزارش کنم؟

یک ایشو باز کنید و نسخهٔ Aimobix، نسخهٔ اندروید، مدل دستگاه، متود و سروری
که امتحان کردید، انتظار شما، اتفاقی که افتاد و مراحل تکرار مشکل را بنویسید.
خروجی گزارش خیلی کمک می‌کند، ولی اول آن را بررسی و بخش‌های حساسش را حذف
کنید، چون گزارش‌ها می‌توانند اطلاعات حساسی داشته باشند.

### Aimobix را از کجا دانلود کنم؟

فقط از صفحهٔ [Releases](https://github.com/Aimobixnet517/Aimobix/releases)
همین مخزن. نسخه‌های منابع ناشناس را نصب نکنید.
