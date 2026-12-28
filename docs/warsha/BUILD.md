# البناء والتطوير

## 1. عبر GitHub (لا يحتاج حاسوباً قوياً)

تحتاج الملف `warsha-merge.bundle` الذي يحمل عمليات الدمج العشر.

1. اعمل Fork للمستودع `appdevforall/CodeOnTheGo`.
2. افتح تبويب **Actions** في نسختك وفعّل Workflows.
3. أضف فرع ورشة إلى نسختك وادفعه. يعمل هذا من Terminal أو Termux أيضاً:

```sh
git clone https://github.com/<حسابك>/CodeOnTheGo.git && cd CodeOnTheGo
git fetch /path/to/warsha-merge.bundle warsha/merge:warsha/merge
git push -u origin warsha/merge
```

   إذا دفعت بـPersonal Access Token فيجب أن يملك صلاحية `workflow`، لأن الفرع يضيف ملف بناء.

4. الدفع إلى `stage` أو إلى أي فرع يبدأ بـ`warsha/` يشغّل **Warsha APK**. النواتج:
   - `warsha-small-apk`: التطبيق بحجم صغير.
   - `warsha-apk`: نسخة التصحيح (Debug)، أكبر حجماً.
   - `warsha-tools-arm64`: أدوات البناء للهاتف (JDK وSDK وGradle).
   - `warsha-reports`: تقارير الاختبارات.

لا يحتاج البناء أي Secrets. بدونها يُوقَّع APK بالمفتاح التجريبي `signing/debug.keystore` المنشور مع المصدر، فتُثبَّت النسخ فوق بعضها، لكن أي شخص يستطيع توقيع تحديث مزيف به. قبل إعطاء التطبيق لغيرك أضف الأسرار الأربعة: `IDE_SIGNING_KEY_BIN` ‏(Keystore بصيغة Base64) و`IDE_SIGNING_ALIAS` و`IDE_SIGNING_STORE_PASS` و`IDE_SIGNING_KEY_PASS`.

## 2. على حاسوبك

المتطلبات: JDK 21، ذاكرة 16 غيغابايت، ومن Android SDK:‏ `platforms;android-36` و`build-tools;36.0.0` و`cmake;3.31.6` و`ndk;29.0.14206865`.

لفتح المشروع في Android Studio اتبع [START-HERE.md](START-HERE.md). إضافة Google Services ترفض العمل دون `app/google-services.json`؛ ينشئ `python3 scripts/warsha-google-services.py` ملفاً لا يخص أي مشروع حقيقي.

```sh
./gradlew :warsha:engine:test          # المحرك وحده، بلا هاتف
./gradlew :app:testV8DebugUnitTest --tests "org.appdevforall.codeonthego.warsha.*"
./gradlew :app:assembleV8Small         # الأصغر: app/build/outputs/apk/v8/small
./gradlew :app:assembleV8Debug         # app/build/outputs/apk/v8/debug
./gradlew :app:assembleV8Assets        # app/build/outputs/assets/assets-arm64-v8a.zip
```

لهواتف 32 بت استبدل `V8` بـ`V7`.

## 3. التثبيت على الهاتف

1. احذف Code on the Go إن كان مثبتاً، فالاثنان يحملان المعرّف نفسه. مشاريعك في `/sdcard/CodeOnTheGoProjects` تبقى.
2. فك ضغط `warsha-tools-arm64` وضع `assets-arm64-v8a.zip` في مجلد **Download**.
3. ثبّت APK وافتحه وأكمل الإعداد.
4. افتح مشروعاً وانتظر انتهاء المزامنة، ثم اضغط **مركز ورشة** في الشريط الجانبي.

بناء `assembleV8Release` يضع الأدوات داخل APK فلا يحتاج الخطوة 2، لكنه يحتاج مفتاح توقيع.

## 4. التطوير

| تريد | المكان |
|---|---|
| أداة جديدة للوكلاء | المواصفة في `Roles.kt`، والتنفيذ في `ToolBox.kt`، واختبار في `SupervisorTest` |
| مزود ذكاء جديد | `warsha/engine/.../ai`، واختبار في `ProvidersTest` |
| شاشة جديدة | `warsha/ui`، وبطاقة في `HubActivity`، والنصوص في اللغات الثلاث وبادئتها `warsha_` |
| قدرة جديدة من المحرر | دالة في `IdeHost` أو `IdeHooks`، ثم تنفيذها في `WarshaIdeHost` |

دمج تحديثات الأصل:

```sh
git remote add upstream https://github.com/appdevforall/CodeOnTheGo.git
git fetch upstream stage && git tag before-merge && git merge upstream/stage
python3 scripts/warsha-branding.py
```

## 5. إصدار جديد

أضف `docs/releases/<الوسم>.md` إلى فرع `stage`. في أول سطرين عنوان الإصدار ورقم عملية البناء الناجحة، ثم نص صفحة الإصدار. ينشر `.github/workflows/warsha-release.yml` الـAPK والأدوات والبصمات تلقائياً، ويضع الوسم على الـcommit الذي بُني منه الـAPK.
