<div align="center">

<img src="docs/images/banner.png" alt="Warsha AI: ابنِ تطبيقات أندرويد من هاتفك مع وكلاء ذكاء يستأذنونك أولاً" width="100%">

<br>

[![تحميل](https://img.shields.io/badge/Download-beta-0F4C5C?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Azzeddine786/CodeOnTheGo/releases/latest)
[![ادعم المشروع](https://img.shields.io/badge/Support-PayPal-F4A259?style=for-the-badge&logo=paypal&logoColor=white)](https://paypal.me/azzddine)

[English](README.md) · **العربية**

</div>

<div dir="rtl">

**ورشة** بيئة تطوير أندرويد كاملة تعمل على هاتفك. اكتب بـKotlin وJava، وابنِ بـGradle حقيقي، ووقّع تطبيقك وافحصه قبل نشره. يعمل معك أحد عشر وكيل ذكاء: يخططون ويعدّلون ويختبرون ويصلحون، **ولا يصل أي تعديل إلى مشروعك قبل أن توافق عليه**.

## شاهده

| مركز ورشة | الوكلاء | مركز النشر |
|:---:|:---:|:---:|
| <img src="docs/images/ar-hub.jpg" width="250" alt="مركز ورشة"> | <img src="docs/images/ar-agents.jpg" width="250" alt="شاشة الوكلاء"> | <img src="docs/images/ar-release.jpg" width="250" alt="تقرير الجاهزية للنشر"> |
| **اكتب ما تريد** | **راجع كل سطر** | **محرر حقيقي** |
| <img src="docs/images/agents-new.jpg" width="250" alt="كتابة الهدف"> | <img src="docs/images/review.jpg" width="250" alt="مراجعة التعديل"> | <img src="docs/images/editor.jpg" width="250" alt="الكود في المحرر"> |

<sub>صور من التطبيق نفسه على هاتف افتراضي بنظام Android 12. ردود نموذج الذكاء فيها مكتوبة مسبقاً.</sub>

## المزايا

- **وكلاء يستأذنون أولاً:** ترى كل تعديل سطراً سطراً. حذف الملفات وتغيير ملفات البناء ينتظرانك دائماً.
- **إصلاح تلقائي:** إذا فشل البناء حاول الوكلاء إصلاحه، وتراجعوا عن كل إصلاح لم ينفع.
- **لا يضيع العمل:** يستمر والشاشة مطفأة، ويُكمل من حيث توقف إذا أغلق أندرويد التطبيق.
- **مفتاحك أنت:** ‏Anthropic أو OpenAI أو Gemini، أو أي خادم متوافق مع OpenAI.
- **من الكود إلى تطبيق موقّع:** محرر وTerminal وGit، وبناء APK وAAB، واختبارات، ومفاتيح توقيع، وتقرير بما قد يرفضه Google Play.
- **خصوصية:** مفاتيح الذكاء مشفرة، وكلمات مرور التوقيع لا تُحفظ، والأسرار في ملفاتك تُخفى قبل الإرسال.

## التثبيت

تحتاج هاتفاً 64 بت بنظام Android 9 أو أحدث، ونحو 6 غيغابايت فارغة.

1. افتح [**Releases**](https://github.com/Azzeddine786/CodeOnTheGo/releases/latest) وحمّل الملفين:
   - `Warsha-AI-…-arm64.apk`: التطبيق.
   - `assets-arm64-v8a.zip`: ‏JDK وAndroid SDK وGradle للهاتف.
2. اترك ملف zip في مجلد **Download** دون فك ضغطه ودون تغيير اسمه.
3. ثبّت الـAPK وافتحه وأكمل الإعداد.
4. أنشئ مشروعاً أو افتح واحداً وانتظر المزامنة، ثم افتح **مركز ورشة** من الشريط الجانبي.
5. لاستعمال الوكلاء أضف مفتاح مزود الذكاء من **الإعدادات**.

> [!IMPORTANT]
> إذا كان Code on the Go الأصلي مثبتاً فاحذفه أولاً، فالاثنان يحملان المعرّف نفسه. مشاريعك في `CodeOnTheGoProjects` تبقى.

## حالة المشروع

هذه نسخة **تجريبية**. البناء والوكلاء وإنشاء المفاتيح وتقرير النشر والاستعادة بعد الإغلاق مختبرة آلياً. أما بناء مشروع على هاتف حقيقي فما زال يحتاج تجاربكم وبلاغاتكم. القائمة الكاملة في [STATUS](docs/warsha/STATUS.md).

## ادعم المشروع

ورشة مجانية وبلا إعلانات. إذا وفّرت عليك وقتاً، فيمكنك المساهمة في استمرارها وفي شراء هواتف للاختبار:

<a href="https://paypal.me/azzddine"><img src="https://img.shields.io/badge/Donate_with-PayPal-F4A259?style=for-the-badge&logo=paypal&logoColor=white" alt="تبرّع عبر PayPal"></a>

## صاحب المشروع

أنشأ Warsha AI ويطوّره **[عزالدين (Azzeddine)](https://github.com/Azzeddine786)**.

## مبني على

ورشة نسخة معدّلة من [**Code on the Go**](https://github.com/appdevforall/CodeOnTheGo) من App Dev for All، وهو امتداد لـ[AndroidIDE](https://github.com/AndroidIDEOfficial/AndroidIDE) من Akash Yadav، ويستعمل [Termux](https://github.com/termux) للـTerminal. المحرر وTerminal وخوادم اللغة وخدمة Gradle من عملهم. أما الوكلاء ومركز ورشة وأدوات البناء والتوقيع والاختبار والنشر فأُضيفت هنا ابتداءً من 27 ديسمبر 2026. لم تُصدر App Dev for All هذه النسخة ولم تعتمدها.

## الرخصة

[GPL-3.0](LICENSE): استعمل ورشة وشاركها وعدّلها. إذا وزّعت نسخة معدّلة فعليك إتاحة مصدرها بالرخصة نفسها. تأتي دون أي ضمان.

</div>
