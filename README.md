# Aimobix

**An Android VPN app that brings several connection methods together in one simple, customizable interface.**

**یک برنامهٔ VPN برای اندروید که چند روش اتصال را در یک محیط ساده و قابل شخصی‌سازی کنار هم قرار می‌دهد.**

[![Stars](https://img.shields.io/github/stars/Aimobixnet517/Aimobix?style=flat-square)](https://github.com/Aimobixnet517/Aimobix/stargazers)
[![Forks](https://img.shields.io/github/forks/Aimobixnet517/Aimobix?style=flat-square)](https://github.com/Aimobixnet517/Aimobix/forks)
[![License](https://img.shields.io/github/license/Aimobixnet517/Aimobix?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](#download--دانلود)

[English](#english) · [Русский](#русский) · [فارسی](#فارسی) · [Download / دانلود](#download--دانلود) · [Contributing](CONTRIBUTING.md)

## Download / دانلود

Get the latest version from the [Releases page](https://github.com/Aimobixnet517/Aimobix/releases).

نسخهٔ آخر را از صفحهٔ [Releases](https://github.com/Aimobixnet517/Aimobix/releases) بگیرید.

**Requirements / نیازمندی:** Android 7.0 or later / اندروید ۷ یا بالاتر. Some connection methods require a compatible account or subscription. Performance, speed, and server availability vary by network, service, and region.

> Only download Aimobix from this repository's Releases page. Do not install copies from unknown sources.
>
> Aimobix را فقط از صفحهٔ Releases همین مخزن دانلود کنید و نسخه‌های منابع ناشناس را نصب نکنید.

## English

### Features

- Connect through **Lantern, Proton VPN, Mozilla VPN, and Tor**
- Google Script method: relays every site and HTTPS app through **your own** free Google Apps Script deployment (SNI fronting to Google edge IPs, auto-scanned on your network); ships a step-by-step setup wizard, multi-relay round-robin, and a one-time local CA install for HTTPS interception
- Choose a connection method and server, and switch between methods
- Manage Mozilla accounts and view usage information when available
- Display the public IP address and connection location when available
- Choose apps to exclude from the VPN (split tunneling)
- DNS settings and ad-blocking options for supported methods
- View connection status and logs, with the option to export logs
- Persian and English language support
- Multiple themes and custom color options

### Connection methods

| Method | Notes |
| --- | --- |
| Lantern | Availability and speed depend on your network and region. |
| Proton VPN | A compatible Proton account may be required. |
| Mozilla VPN | A compatible Mozilla account/subscription may be required; usage information is shown when available. |

If one method does not connect on your network, try another method or server before reporting a bug — availability differs a lot between networks and regions.

### Privacy and safety

- Your traffic goes through the connection method and provider you choose, so review that provider's privacy policy as well.
- Exported connection logs can contain sensitive details. Review and redact them before sharing a log in a public issue.
- Never share your account password, tokens, or private keys in an issue, screenshot, or log.

### Support

Found a bug or have a suggestion? [Open an issue](https://github.com/Aimobixnet517/Aimobix/issues) and include:

- Aimobix version and Android version
- Device model
- Connection method and server/region you tried
- What you expected, what happened instead, and steps to reproduce
- A redacted log export, if relevant

## Русский

**Aimobix** — приложение VPN для Android, которое объединяет несколько способов подключения в простом и настраиваемом интерфейсе.

### Возможности

- Подключение через **Lantern, Proton VPN, Mozilla VPN и Tor**
- Метод «Google Script»: весь сайт и любые HTTPS-приложения идут через **ваше собственное** бесплатное развёртывание Google Apps Script (SNI-фронт к Google edge IP, автоматически сканируются в вашей сети); внутри — пошаговый мастер настройки, round-robin нескольких реле и одноразовая установка локального CA для перехвата HTTPS
- Выбор способа подключения и сервера, а также переключение между способами
- Управление учётными записями Mozilla и просмотр информации об использовании, если она доступна
- Отображение публичного IP-адреса и местоположения подключения, если они доступны
- Выбор приложений, которые не будут использовать VPN
- Настройки DNS и блокировки рекламы для поддерживаемых способов подключения
- Просмотр состояния подключения и журналов с возможностью экспорта
- Поддержка персидского и английского языков
- Различные темы и выбор пользовательских цветов

**Требования:** Android 7 или новее. Для некоторых способов подключения требуется совместимая учётная запись или подписка. Работа, скорость и доступность серверов зависят от сети, сервиса и региона.

Скачать последнюю версию: [Releases](https://github.com/Aimobixnet517/Aimobix/releases). Сообщить о проблеме: [Issues](https://github.com/Aimobixnet517/Aimobix/issues).

## فارسی

### امکانات

- اتصال از طریق **Lantern، Proton VPN، Mozilla VPN و Tor**
- متود «گوگل اسکریپت»: همهٔ سایت‌ها و اپ‌های HTTPS از طریق **استقرار رایگان گوگل اپز اسکریپت خودتان** عبور می‌کنند (SNI فرانت به IPهای Google edge — اسکن خودکار روی شبکهٔ خودتان)؛ داخل برنامه: راهنمای گام‌به‌گام، رله‌های چندتایی با چرخش، و نصب یک‌بارهٔ CA محلی برای HTTPS
- انتخاب متود و سرور و جابه‌جایی بین روش‌های اتصال
- مدیریت حساب‌های موزیلا و مشاهدهٔ اطلاعات مصرف، در صورت در دسترس بودن
- نمایش IP عمومی و اطلاعات موقعیت اتصال، در صورت دسترسی
- انتخاب برنامه‌هایی که از VPN استفاده نکنند
- تنظیمات DNS و گزینه‌های فیلتر تبلیغات برای متودهای پشتیبانی‌شده
- نمایش وضعیت و گزارش اتصال، با امکان خروجی‌گرفتن از گزارش
- پشتیبانی از زبان‌های فارسی و انگلیسی
- تم‌های متنوع و امکان انتخاب رنگ دلخواه

### روش‌های اتصال

| متود | توضیح |
| --- | --- |
| Lantern | دسترسی و سرعت به شبکه و منطقهٔ شما بستگی دارد. |
| Proton VPN | ممکن است به حساب سازگار Proton نیاز داشته باشد. |
| Mozilla VPN | ممکن است به حساب یا اشتراک سازگار Mozilla نیاز داشته باشد؛ اطلاعات مصرف در صورت دسترسی نمایش داده می‌شود. |

اگر یک متود روی شبکهٔ شما وصل نشد، قبل از گزارش خطا متود یا سرور دیگری را امتحان کنید؛ دسترسی بین شبکه‌ها و منطقه‌ها خیلی متفاوت است.

### حریم خصوصی و امنیت

- ترافیک شما از طریق متود و ارائه‌دهنده‌ای که انتخاب می‌کنید عبور می‌کند؛ سیاست حریم خصوصی همان ارائه‌دهنده را هم بررسی کنید.
- گزارش‌های اتصال ممکن است اطلاعات حساسی داشته باشند؛ قبل از اشتراک عمومی، آن‌ها را بررسی و بخش‌های حساس را حذف کنید.
- رمز حساب، توکن یا کلید خصوصی خود را هرگز در ایشو، اسکرین‌شات یا گزارش به اشتراک نگذارید.

### پشتیبانی

خطا یا پیشنهادی دارید؟ یک [Issue](https://github.com/Aimobixnet517/Aimobix/issues) باز کنید و این موارد را بنویسید:

- نسخهٔ Aimobix و نسخهٔ اندروید
- مدل دستگاه
- متود اتصال و سرور/منطقه‌ای که امتحان کردید
- انتظار شما، اتفاقی که افتاد و مراحل تکرار مشکل
- خروجی گزارشِ پاک‌سازی‌شده، اگر مرتبط است

## Contributing / مشارکت

Contributions to documentation, translations, testing, and bug reports are welcome. See [CONTRIBUTING.md](CONTRIBUTING.md).

مشارکت در مستندات، ترجمه، تست و گزارش خطا خوش‌آمد است. راهنما: [CONTRIBUTING.md](CONTRIBUTING.md).

## License / مجوز

Licensed under the [Apache License 2.0](LICENSE). Any redistribution must retain the [NOTICE](NOTICE) file and credit **Aimobix** as the original project, as described in NOTICE.

Lantern, Proton VPN, and Mozilla VPN are names of their respective owners.
