# مترجم فيديو إلى العربية

يحتوي المستودع على طريقتين:

1. **تطبيق أندرويد (APK)** في [`android-app/`](android-app/README.md) — بدون مفتاح API، يبنيه GitHub Actions.
2. **أداة سطر الأوامر** `subtitle.py` أسفل هذا الملف (تستخدم Whisper + ترجمة + FFmpeg).

## تطبيق أندرويد (APK)

افتح **Actions** ← **Build Android APK** ← **Run workflow**، ثم حمّل الأرتفاع `video-translator-apk` من صفحة التشغيل وثبّت `app-debug.apk`.
رابط مباشر: https://github.com/Alie50/video-translator/actions/workflows/build-apk.yml

## أداة سطر الأوامر `subtitle.py`

تضيف **ترجمة عربية محروقة داخل الصورة** إلى فيديو mp4، وتنتج أيضاً ملف `.srt` مستقلاً.

## المميزات

- استخراج الصوت تلقائياً بـ FFmpeg (16kHz mono PCM).
- النسخ بتوقيتات دقيقة لكل جملة باستخدام **faster-whisper** (مع دعم `word_timestamps` لضبط بداية/نهاية الجملة بدقة الكلمة).
- ترجمة كل جملة إلى العربية؛ والجمل التي تكون عربية أصلاً تُترك كما هي مع الاحتفاظ بتوقيتها.
- ملف SRT قياسي بتوقيتات `HH:MM:SS,mmm`.
- حرق الترجمة **داخل الصورة** في الأسفل وسطاً: نص أبيض بحد أسود رفيع، بدون أشرطة إضافية ولا تغيير في الحجم.
- يحترم النص المكتوب أصلاً في شريط أسود أعلى الصورة (مثل `This offer is available now`): لا يُترجم ولا يُغطّى ولا يُعدَّل، لأننا لا نلمس الصورة أعلى الإطار.
- خط عربي مضمّن (`assets/NotoNaskhArabic-Regular.ttf`)، و libass يتولّى تشكيل العربية واتجاهها من اليمين لليسار.

## التثبيت

1) ثبّت FFmpeg:

```bash
# Debian / Ubuntu / Kali
sudo apt update && sudo apt install -y ffmpeg
# Android (Termux)
pkg install ffmpeg
# macOS
brew install ffmpeg
```

2) ثبّت مكتبات Python:

```bash
python3 -m pip install -r requirements.txt
```

> على الأجهزة الضعيفة استخدم النموذج `tiny` لتقليل الرام:
> `python subtitle.py input.mp4 --lang ar --model tiny --device cpu`
>
> إن رفض pip التثبيت بسبب PEP 668 (Kali/Debian)، استخدم virtualenv أو:
> `python3 -m pip install --target=~/pylibs -r requirements.txt`
> ثم `PYTHONPATH=~/pylibs python3 subtitle.py ...`

## الاستخدام

```bash
# الاستخدام الأساسي
python subtitle.py input.mp4 --lang ar

# نموذج أصحّ وأسرع على الهاتف
python subtitle.py input.mp4 --lang ar --model tiny --device cpu

# تحديد مخرج وخط وحجم
python subtitle.py input.mp4 --lang ar --out result.mp4 --font-size 34

# ترجمة عبر OpenAI (يحتاج مفتاحاً في المتغير OPENAI_API_KEY)
OPENAI_API_KEY=sk-... python subtitle.py input.mp4 --lang ar --translator openai
```

الناتج:
- `input_ar.mp4` — الفيديو بالترجمة المحروقة.
- `input_ar.srt` — ملف الترجمة المستقل.

### مزوّد الترجمة

- الافتراضي `auto`: إن وُجد `OPENAI_API_KEY` استُخدم OpenAI، وإلا استُخدم `deep-translator` (Google ثم MyMemory كاحتياطي عند حجب IP، كلاهما مجاني بلا مفتاح).
- `--translator google` أو `--translator openai` لفرض أحدهما.
- إذا تعذّر الاتصال بالإنترنت، استخدم `--srt` مع ملف ترجمة جاهز لتخطّي النسخ والترجمة.

### خيارات مفيدة

| الخيار | المعنى |
|---|---|
| `--srt file.srt` | استخدام ترجمة جاهزة (يتخطّى Whisper والترجمة) |
| `--source-lang en` | تثبيت لغة الكلام إن كانت معروفة |
| `--shape` | تشكيل النص بـ `arabic-reshaper` + `python-bidi` قبل الحرق (احتياطي) |
| `--keep-wav` | الاحتفاظ بملف الصوت المؤقت |
| `--font PATH` | خط عربي بديل |
| `--font-size N` | حجم الخط (افتراضي: تلقائي حسب ارتفاع الفيديو) |

## الاختبار على عيّنة قصيرة

```bash
# 1) أنشئ فيديو تجريبي 6 ثوانٍ فيه شريط أسود ونص إنجليزي في الأعلى
python tests/make_sample.py

# 2) شغّل التطبيق بترجمة جاهزة (أسرع اختبار لحرق العربية وسلامة الشريط العلوي)
python subtitle.py tests/sample.mp4 --lang ar --srt tests/sample.srt

# 3) افتح النتيجة tests/sample_ar.mp4 وتأكد أن:
#    - النص "This offer is available now" في الأعلى لم يتغير.
#    - الترجمة العربية تظهر أسفل الصورة داخل الإطار، بحروف متصلة ومن اليمين لليسار.
```

لاختبار المسار الكامل (نسخ + ترجمة) استخدم مقطعاً قصيراً فيه كلام واضح:

```bash
python subtitle.py speech.mp4 --lang ar --model tiny --device cpu --translator google
```

## معالجة الأخطاء

| الخطأ | الرسالة | الحل |
|---|---|---|
| ملف غير موجود | `الملف غير موجود: ...` | تحقق من المسار |
| FFmpeg غير مثبت | `ffmpeg غير مثبت` | ثبّته من قسم التثبيت |
| لا يوجد صوت | `لا يوجد مسار صوت في الفيديو` | استخدم `--srt` أو فيديو فيه صوت |
| مكتبة نسخ مفقودة | `مكتبة النسخ غير مثبتة` | `pip install faster-whisper` |
| ترجمة غير متاحة | `فشل ترجمة Google` / `OPENAI_API_KEY غير مضبوط` | تحقق من الإنترنت أو اضبط المفتاح أو استخدم `--srt` |

## ملاحظة عن الخط

الخط المضمّن من Noto Project ومرخّص بموجب **SIL Open Font License 1.1**. libass (المستخدم في `subtitles` filter) يدعم تشكيل العربية و RTL تلقائياً عند توفر خط يدعمها.
