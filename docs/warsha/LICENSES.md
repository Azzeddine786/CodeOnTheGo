# التراخيص

هذا جرد تقني وليس استشارة قانونية.

## المنتج المدمج: GPL-3.0-or-later

Code on the Go وAndroidIDE مرخصان بـGPL-3.0 أو أحدث، فالمنتج المدمج كله كذلك، بما فيه كود ورشة. عند إعطاء التطبيق لأي شخص:

1. أتح الكود المصدري الكامل لنفس الإصدار، مع سكربتات البناء. أسهل طريقة: مستودع عام ووسم لكل إصدار.
2. أبقِ ملف `LICENSE` وإشعارات حقوق النشر في رؤوس الملفات.
3. بيّن أن النسخة معدّلة وتاريخ التعديل.
4. لا تضف شروطاً تمنع المستلم من التعديل أو إعادة التوزيع. يمكنك البيع، لكن المشتري يملك الحقوق نفسها.
5. الأسماء والشعارات لا تمنحها الرخصة. لذلك استُبدل اسم Code on the Go وأيقونته، وبقي ذكر الأصل في شاشة «حول».

## ما أضافه الدمج

| المكون | الرخصة | الوضع |
|---|---|---|
| كود ورشة | GPL-3.0-or-later | مكتوب من الصفر |
| `com.android.tools.build:apksig` | Apache-2.0 | متوافقة مع GPL-3.0 |
| ملف اختبار `sample-unsigned.apk` | Apache-2.0 ‏(AOSP) | الإشعار بجانبه. لا يدخل في التطبيق |

## مكونات مضمّنة في الأصل

| المكون | الرخصة | ملاحظة |
|---|---|---|
| `subprojects/pebble` | BSD-3-Clause | |
| `subprojects/sqlite-android`، ‏`sqlite-js` | Apache-2.0، وMIT لـQuickJS، وملكية عامة لـSQLite | |
| `tree-sitter-javascript` | MIT | |
| `termux` | GPL-3.0-only، وبعض الملفات MIT أو Apache-2.0 | حسب `termux-shared/LICENSE.md` |
| `composite-builds/build-deps`: ‏javac وjaxp وjdk-* | GPL-2.0-only مع Classpath Exception | 1038 ملفاً |
| `composite-builds/build-deps/jdt` | EPL | 45 ملفاً. **راجعه**: توافق EPL مع GPL-3.0 يتوقف على نص كل ملف |
| Shizuku | Apache-2.0 | |
| الوثائق والكتب | CC BY 4.0 وغيرها | مذكورة في README |

## اعتماديات Maven الرئيسية

معرفتي بهذه الرخص عامة، ولم تُستخرج من ملفات POM لأن Maven كان محجوباً. شغّل إضافة تقرير تراخيص قبل أول إصدار عام.

- Apache-2.0: ‏AndroidX وKotlin وGuava وGson وOkHttp وRetrofit وKoin وAGP.
- LGPL-2.1: ‏sora-editor.
- EDL/BSD: ‏JGit. ‏EPL-2.0: ‏LSP4J.
- MIT: ‏SLF4J وjsoup وSentry SDK.
- غير حرة: ‏Firebase Analytics وGoogle Services. **راجعها**: ربط مكتبات غير حرة بتطبيق GPL نقطة خلافية ورثناها من الأصل، وإزالتها هي الخيار الأنظف.

## نقطة تحتاج قرارك قبل التوزيع

التطبيق المجمّع يوزّع Android SDK داخله. اتفاقية Android SDK من Google تقيّد إعادة توزيعه. الأصل يفعل ذلك، لكن المسؤولية تنتقل إليك عند توزيع نسختك. البديل: تنزيل المنصة من Google على جهاز المستخدم بعد قبوله الاتفاقية، وهذا ما تفعله شاشة SDK الجديدة.
