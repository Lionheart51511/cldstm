# Abdo CloudStream Extensions

إضافات CloudStream مكتوبة بـKotlin:

| الإضافة | الموقع | الحالة على جهاز المستخدم |
|---|---|---|
| egybesttv_abdo | egybesttv.net | نسخة 3 (جودات منفصلة + إعادة تسمية) — بانتظار تجربة المستخدم على الجهاز |
| cimanowtv_abdo | cimanow.cc | نسخة 8 (إعادة تسمية + جودات منفصلة) — تصفح فقط، التشغيل محجوب ببوابة الموقع |
| egydead_abdo | egydeead.net | نسخة 12 (جودات منفصلة) — بانتظار تجربة المستخدم على الجهاز |
| mycima_abdo | vid.mycima.cc | نسخة 2 (جودات منفصلة) — بانتظار تجربة المستخدم على الجهاز |
| qfilm_abdo | a.qfilm.tv | نسخة 2 (جودات منفصلة + مصادر تحميل) — بانتظار تجربة المستخدم على الجهاز |
| egybest_2_abdo | egybeest.com | نسخة 2 (جودات منفصلة + مصادر تحميل) — بانتظار تجربة المستخدم على الجهاز |
| vidbox_abdo | vidbox.cx | نسخة 1 (بحث بالإنجليزية فقط) — بانتظار تجربة المستخدم على الجهاز |
| arabseed_abdo | myseed.tv | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| aflaam_abdo | aflaam.com | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| movizland_abdo | movizland.tv | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |

## البناء
```bash
./gradlew make makePluginsJson
```
الناتج: ملف `.cs3` في `build/` لكل موديول، و`build/plugins.json` في الروت.

## النشر على GitHub
ارفع المشروع على ريبو GitHub، والـworkflow في `.github/workflows/build.yml` هيبني الإضافات السبع عند كل push وينشر ملفات `.cs3` و`plugins.json` و`repo.json` على برانش `builds`. بعدها ضيف الرابط التالي في CloudStream (Settings ← Extensions ← Add repository):

```
https://raw.githubusercontent.com/Lionheart51511/cldstm/builds/repo.json
```

## التثبيت المحلي
انقل ملف `.cs3` إلى `Internal storage/Cloudstream3/plugins` (لاحظ رقم 3)، وفعّل All files access لـCloudStream، وأعد فتح التطبيق. لو الدومين محجوب (خطأ `0.0.0.0:443`) غيّر Private DNS إلى `dns.google`.
| faselhd_abdo | faselhd.online | نسخة 3 (360/480/720 فقط + fallback) — بانتظار تجربة المستخدم على الجهاز |
| fushaar_abdo | fushaar.my | نسخة 1 (أفلام فقط) — بانتظار تجربة المستخدم على الجهاز |
| wecima_abdo | wecima.beauty (مرآة وي سيما؛ الدومين الأصلي weciema.net محجوب بـ Cloudflare) | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| tuktukcinemas_abdo | tuktukcinemas.com | نسخة 1 (تصفح عبر WP REST API، تشغيل عبر CloudflareKiller) — بانتظار تجربة المستخدم على الجهاز |
| cima4u_abdo | c4u.top | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| akwam_abdo | akwam.ss | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| cimaclub_abdo | w.cimacub.com | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| cinemalek_abdo | cimaleek.my | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| topcinema_abdo | topcineema.com (بديل هلا سيما الميت) | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| cimawbas_abdo | cimawbas.co | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| shahid4u_abdo | shhed4u.com (بديل أفلامكو الميت) | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| moviztime_abdo | moviztime.boats | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| qissateshq_abdo | qeseh.net (بديل دار داركم الميت) | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| arabflix_abdo | ser.3rbflix.tv (بديل سيما تيكتس الميت) | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| krmalek_abdo | krmalek.fit (بديل هلا تيوب الميت) | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| shahiidanime_abdo | shahiid-anime.net (بديل أنيميات الميت) | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| stardima_abdo | stardima.com (بديل أوك أنمي الميت) | نسخة 1 — بانتظار تجربة المستخدم على الجهاز |
| abdo_txcima | 1xb.txcima.com | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_watanflix | watanflix.com | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_krmzi | krmzi.org | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_ristoanime | ristoanime.cc | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_yaflam | m.yaflam.com | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_cartoon4arab | cartoon4arab.com | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_aradramatv | aradramatv.cc | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_dramacafe | dramacafe.co | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_cimastream | cimastream.live | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_alooytv | alooytv.tv | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_aflamhd | aflamhd.com | نسخة 1 — التشغيل غير مؤكد، بانتظار تجربة الجهاز |
| abdo_arabictoons | arabic-toons.com | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_cinmawatch | cinma.watch | نسخة 1 — التشغيل غير مؤكد، بانتظار تجربة الجهاز |
| abdo_hindyo | hindyo.com | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_shofha | w.shofha.tv | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_onlinewrestling | online-wrestling.info | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_shahidflix | shahidflix.com | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_larozatv | larozatv.com | نسخة 1 — بانتظار تجربة الجهاز |
| abdo_shooflive | shooflive.watch | نسخة 1 — بانتظار تجربة الجهاز |
