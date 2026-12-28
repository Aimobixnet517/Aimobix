# Aimobix

## English

**Aimobix** is an Android VPN app that brings several connection methods together in a simple, customizable interface.

### Features

- Connect through **Lantern, Proton VPN, Mozilla VPN, and Tor**
- **Google Script** uses your own Apps Script deployment. Web mode handles HTTP on port 80 and compatible HTTPS on port 443. HTTPS requires trust in a local CA and exposes plaintext to your script. Other ports and UDP are blocked in web mode. Enable **گوگل اسکریپت + موزیلا** in **زنجیره اتصال → ترکیبی** and reconnect to route only TCP/80 to Apps Script and other TCP and UDP traffic through your signed-in Mozilla tunnel. Hybrid mode needs no user CA and displays the Mozilla exit IP. Excluded apps bypass both routes.
- Choose a connection method and server, and switch between methods
- Manage Mozilla accounts and view usage information when available
- Display the public IP address and connection location when available
- Choose apps to exclude from the VPN
- DNS settings and ad-blocking options for supported methods
- View connection status and logs, with the option to export logs
- Persian and English language support
- Multiple themes and custom color options

**Requirements:** Android 7 or later. Some methods require a compatible account or subscription. Performance, speed, and server availability vary by network, service, and region.

## Русский

**Aimobix** — приложение VPN для Android, которое объединяет несколько способов подключения в простом и настраиваемом интерфейсе.

### Возможности

- Подключение через **Lantern, Proton VPN, Mozilla VPN и Tor**
- **Google Script** использует ваш проект Apps Script. Веб-режим поддерживает HTTP на порту 80 и совместимые HTTPS-приложения на порту 443. Для HTTPS нужно доверие локальному сертификату CA, а скрипт получает данные в открытом виде. Остальные порты и UDP заблокированы. Для гибридного режима войдите в Mozilla, включите «گوگل اسکریپت + موزیلا» в «زنجیره اتصال → ترکیبی» и подключитесь заново. Только TCP/80 идёт через скрипт, остальной TCP и UDP идут через Mozilla. Сертификат CA не нужен. Отображается IP Mozilla. Исключённые приложения обходят оба маршрута.
- Выбор способа подключения и сервера, а также переключение между способами
- Управление учётными записями Mozilla и просмотр информации об использовании, если она доступна
- Отображение публичного IP-адреса и местоположения подключения, если они доступны
- Выбор приложений, которые не будут использовать VPN
- Настройки DNS и блокировки рекламы для поддерживаемых способов подключения
- Просмотр состояния подключения и журналов с возможностью экспорта
- Поддержка персидского и английского языков
- Различные темы и выбор пользовательских цветов

**Требования:** Android 7 или новее. Для некоторых способов подключения требуется совместимая учётная запись или подписка. Работа, скорость и доступность серверов зависят от сети, сервиса и региона.

## فارسی

**Aimobix** یک برنامهٔ VPN برای اندرویده که چند روش اتصال رو در یک محیط ساده و قابل شخصی‌سازی کنار هم قرار می‌ده.

### امکانات

- اتصال از طریق **Lantern، Proton VPN، Mozilla VPN و Tor**
- **گوگل اسکریپت** در حالت وب، HTTP روی پورت ۸۰ و HTTPS سازگار روی پورت ۴۴۳ را به اسکریپت شخصی شما می‌فرستد. برای HTTPS در این حالت باید برنامهٔ مقصد گواهی محلی را بپذیرد و محتوای رمزگشایی‌شده در اختیار اسکریپت قرار می‌گیرد. پورت‌های دیگر و UDP مسدود می‌شوند. برای حالت ترکیبی ابتدا وارد حساب موزیلا شوید، سپس در «زنجیره اتصال» بخش «ترکیبی» گزینهٔ «گوگل اسکریپت + موزیلا» را روشن کنید و دوباره وصل شوید. فقط TCP روی پورت ۸۰ به اسکریپت می‌رود. سایر اتصال‌های TCP و UDP از موزیلا می‌گذرند. در این حالت نیازی به نصب گواهی نیست و IP موزیلا نمایش داده می‌شود. برنامه‌های مستثنا از هر دو مسیر خارج‌اند.
- انتخاب متود و سرور و جابه‌جایی بین روش‌های اتصال
- مدیریت حساب‌های موزیلا و مشاهدهٔ اطلاعات مصرف، در صورت در دسترس بودن
- نمایش IP عمومی و اطلاعات موقعیت اتصال، در صورت دسترسی
- انتخاب برنامه‌هایی که از VPN استفاده نکنند
- تنظیمات DNS و گزینه‌های فیلتر تبلیغات برای متودهای پشتیبانی‌شده
- نمایش وضعیت و گزارش اتصال، با امکان خروجی‌گرفتن از گزارش
- پشتیبانی از زبان‌های فارسی و انگلیسی
- تم‌های متنوع و امکان انتخاب رنگ دلخواه

**نیازمندی:** اندروید ۷ یا بالاتر. بعضی متودها به حساب کاربری یا اشتراک سازگار نیاز دارند. عملکرد، سرعت و دسترسی به سرورها بسته به شبکه، سرویس و منطقه متفاوت است.


### زنجیره اتصال و سایفون

- در صفحهٔ خانه «زنجیره اتصال» را بزنید. روش اول پیش‌فرض گوگل اسکریپت است. در تب پشتیبان یک روش دیگر یا «بدون پشتیبان» را انتخاب کنید. تنظیمات ذخیره‌شده برای اتصال بعدی با روش اول هم اعمال می‌شوند.
- در صورت شکست راه‌اندازی یا سه بررسی ناموفق متوالی، برنامه یک بار پشتیبان را امتحان می‌کند. مسیر قبلی هنگام تعویض قطع می‌شود و ممکن است اینترنت مستقیم برقرار شود. برای جلوگیری از عبور مستقیم، گزینهٔ مسدودکردن اتصال بدون VPN را در اندروید بررسی کنید.
- برای مسیر دومرحله‌ای «تور سپس سایفون» را فعال کنید و سایفون را انتخاب کنید. در این حالت پراکسی و روش دستی سایفون کنار گذاشته می‌شوند. مسیر ترکیبی گوگل و موزیلا ترافیک را بین دو روش تقسیم می‌کند.
- در تنظیمات سایفون روش مستقیم، CDN، آی‌پی تمیز، رله کاربران، کاندوئیت شخصی یا پراکسی را انتخاب کنید. آی‌پی تمیز به شناسهٔ CDN و IPv4 نیاز دارد. کاندوئیت شخصی شناسهٔ جفت‌سازی می‌خواهد. نشانی پراکسی باید شامل نوع و پورت باشد، مثلاً `https://proxy.example:443` یا `socks5://proxy.example:1080`. در این نسخه سایفون TCP و DNS را پشتیبانی می‌کند.
- «بروزرسانی داخلی» فهرست‌ها و نسخه‌های پشتیبانی‌شده را بررسی می‌کند. بررسی روزانه به زمان‌بندی اندروید و وجود شبکه وابسته است. سایفون فهرست‌های امضاشده را هنگام اتصال مدیریت می‌کند. فایل اجرایی موتور با نصب نسخهٔ امضاشدهٔ جدید عوض می‌شود.

### Psiphon build notes

Run `bash scripts/prepare-psiphon.sh` before configuring Gradle for a full build.
The preview source set intentionally marks the method unavailable without its AAR.
The draft uses the reference project's generic identifiers. Before distributing,
obtain assigned public client configuration from Psiphon, replace the identifiers
in `app/src/main/assets/psiphon.json`, and review the combined license requirements
in THIRD_PARTY_NOTICES.md. No sponsor-specific access is implied.
