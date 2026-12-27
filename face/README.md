# Tekit Face

`face/` is an independent Android Gradle build with a Kotlin library and a camera demo. The library accepts upright, unmirrored frames and owns inference, owner templates, and session decisions. The demo starts foreground camera sessions and displays their results. The library uses on-device ONNX Runtime inference and Android Keystore-backed storage.

## Models

- [Qualcomm AI Hub MobileFaceNet v0.70.0](https://huggingface.co/qualcomm/MobileFaceNet/tree/23c442e) supplies RetinaFace and MobileFaceNet. RetinaFace takes a 640×640 RGB tensor. Its boxes and five landmarks are mapped back to source coordinates. The aligned 112×112 crop is passed to Qualcomm's recognizer with its built-in flip augmentation. L2-normalized embeddings are compared by cosine similarity.
- [MiniFASNetV2](https://github.com/minivision-ai/Silent-Face-Anti-Spoofing/tree/b6d5f04ad78778917853b25c778acef6d5626d15) uses the 2.7× crop profile, an 80×80 BGR input with pixel values from 0 to 255, and live class 1. The demo uses this single checkpoint. Its presentation check is an RGB classifier whose performance depends on the camera, lighting and presentation medium.
- Owner templates contain five normalized embeddings encrypted under an app-local Android Keystore key and stored in the app's no-backup directory. The key alias identifies the model release and alignment profile. Use matching templates for a given profile, and clear and re-enroll when changing it.

## Inference backend

`FaceEngine` defaults to `FaceBackend.CPU`. Select `FaceBackend.NNAPI` or enable **Prefer NNAPI acceleration** in the demo to use the Android NNAPI execution provider for supported operators across all three models. ONNX Runtime runs remaining operators on CPU. On API 29 and above, the module disables NNAPI's reference CPU device to favor hardware and ONNX Runtime's own CPU kernels. If a model session fails to initialize or run via NNAPI, that model is retried on CPU. Android Emulator images using Ranchu or Goldfish run on CPU to avoid native failures in the sample NNAPI stack. Hardware coverage and speed depend on the device driver and model graph. Compare scores and latency across backends before selecting one for deployment.

## Sessions

1. **Enrollment** collects five presentation-checked samples of the same face, at least 250 ms apart. A brief missed detection or low-quality frame preserves accepted samples. A face mismatch, multiple faces, a failed presentation check, or more than 15 seconds without an accepted sample clears the pending samples. The demo shows the accepted count, current guidance, and the last restart reason. The caller authorizes enrollment.
2. **Unlock** requires two consecutive presentation-checked owner matches. The demo displays the decision.
3. **Theft risk** admits one face in the interaction area only after at least four observations spanning 1.5 seconds. Brief appearances, distant people and ambiguous scenes do not reach owner comparison. The gate uses calibrated relative eye spacing, or synchronized per-face depth when supplied. Two consecutive presentation-checked scores below the conservative non-match threshold return a latched `RISK_CONFIRMED` for that session. The demo displays the lock signal. The library caller owns any lock action.

Calibrate the proximity, owner-match and presentation thresholds for each camera configuration before deployment. The demo uses prototype thresholds. Test normal owner use, walking and seated bystanders, multiple people leaning in, lighting and orientation changes, and printed and screen presentations.

## Build and run

Set `JAVA_HOME` to a JDK supported by the repository Gradle wrapper and `ANDROID_HOME` to an Android SDK with platform 37.2. From the repository root, use a Python 3.12 environment to prepare the model assets. The script verifies the pinned Qualcomm archive and MiniFASNet inputs before writing local assets under `face/models/`.

```powershell
python -m pip install torch==2.9.1 --index-url https://download.pytorch.org/whl/cpu
python -m pip install onnx==1.24.0
python face/tools/prepare_models.py
.\gradlew.bat -p face testDebugUnitTest :demo:assembleDebug
```

The demo APK is at `face/demo/build/outputs/apk/debug/demo-debug.apk`. Choose an Android emulator and pass its serial explicitly to ADB.

```powershell
adb -s emulator-5560 install -r face/demo/build/outputs/apk/debug/demo-debug.apk
adb -s emulator-5560 shell am start -n io.tekit.face.demo/.FaceActivity
```
