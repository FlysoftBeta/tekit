# Tekit Face

`face/` is an independent Android Gradle build with a Kotlin library and a camera demo. The library accepts upright, unmirrored frames and owns inference, owner templates, and session decisions. The demo starts foreground camera sessions and displays their results. The library uses on-device ONNX Runtime inference and Android Keystore-backed storage.

## Models

- [Qualcomm AI Hub MobileFaceNet v0.70.0](https://huggingface.co/qualcomm/MobileFaceNet/tree/23c442e) supplies RetinaFace and MobileFaceNet. RetinaFace takes a 640×640 RGB tensor. Its boxes and five landmarks are mapped back to source coordinates. The aligned 112×112 crop is passed to Qualcomm's recognizer with its built-in flip augmentation. L2-normalized embeddings are compared by cosine similarity.
- [MiniFASNetV2](https://github.com/minivision-ai/Silent-Face-Anti-Spoofing/tree/b6d5f04ad78778917853b25c778acef6d5626d15) uses the 2.7× crop profile, an 80×80 BGR input with pixel values from 0 to 255, and live class 1. The demo uses this single checkpoint. Its presentation check is an RGB classifier whose performance depends on the camera, lighting and presentation medium.
- Owner templates contain five normalized embeddings encrypted under an app-local Android Keystore key and stored in the app's no-backup directory. The key alias identifies the model release and alignment profile. Use matching templates for a given profile, and clear and re-enroll when changing it.

## Inference backend

`FaceEngine` defaults to `FaceBackend.CPU`. Select `FaceBackend.NNAPI` or enable **Prefer NNAPI acceleration** in the demo to use the Android NNAPI execution provider for supported operators across all three models. ONNX Runtime runs remaining operators on CPU. On API 29 and above, the module disables NNAPI's reference CPU device to favor hardware and ONNX Runtime's own CPU kernels. If a model session fails to initialize or run via NNAPI, that model is retried on CPU. If two consecutive over-limit frame gaps interrupt an active proximity check, the engine switches its NNAPI model sessions to CPU for the remaining engine lifetime. Android Emulator images using Ranchu or Goldfish run on CPU to avoid native failures in the sample NNAPI stack. Hardware coverage and speed depend on the device driver and model graph. Compare scores and latency across backends before selecting one for deployment.

## Sessions

1. **Enrollment** guides the user through three frontal samples, a slight turn left, and a slight turn right. The side samples must match at least two frontal samples at the enrollment side threshold. Detection gaps, multiple faces, a track change, and failed presentation checks pause capture and require a frontal recheck before side capture resumes. A skipped sample preserves progress. Enrollment restarts after 20 seconds without an accepted sample. The caller authorizes enrollment.
2. **Unlock** requires two consecutive presentation-checked owner matches within three seconds. A session times out after 12 seconds. The demo shows when one owner match is awaiting confirmation.
3. **Theft risk** admits one face in the interaction area only after at least four observations spanning 1.5 seconds. Brief appearances, distant people and ambiguous scenes do not reach owner comparison. The gate uses calibrated relative eye spacing, or synchronized per-face depth when supplied. A verified owner remains associated with an uninterrupted face track. `OWNER_TRACKED` reports continuity when a later frame gives an inconclusive or low match score. Face loss, ambiguity, a track change, or a frame gap clears the association. An unverified track can request an owner re-check after at least three frontal, presentation-checked samples below the theft-risk threshold over at least 1.2 seconds. The demo defaults to a threshold of 0.30. `RECHECK_REQUIRED` is an advisory result. The caller owns re-authentication and any lock decision.

Calibrate the proximity, owner-match and presentation thresholds for each camera configuration before deployment. The demo uses prototype thresholds. Test normal owner use, walking and seated bystanders, multiple people leaning in, lighting and orientation changes, and printed and screen presentations.

## Build and run

Set `JAVA_HOME` to a JDK supported by the repository Gradle wrapper and `ANDROID_HOME` to an Android SDK with platform 37.2. From the repository root, use a Python 3.12 environment to prepare the model assets. The script verifies the pinned Qualcomm archive and MiniFASNet inputs before writing local assets under `face/models/`.

```powershell
python -m pip install torch==2.16.0 --index-url https://download.pytorch.org/whl/cpu
python -m pip install onnx==1.24.0
python face/tools/prepare_models.py
.\gradlew.bat -p face testDebugUnitTest :demo:assembleDebug
```

The demo APK is at `face/demo/build/outputs/apk/debug/demo-debug.apk`. Choose an Android emulator and pass its serial explicitly to ADB.

```powershell
adb -s emulator-5560 install -r face/demo/build/outputs/apk/debug/demo-debug.apk
adb -s emulator-5560 shell am start -n io.tekit.face.demo/.FaceActivity
```

## Public recognition benchmark

The optional JVM benchmark uses the [LFW funneled images](https://figshare.com/ndownloader/files/5976015) and [development test pairs](https://figshare.com/ndownloader/files/5976009). Extract the images into an evaluation directory containing both `lfw_funneled/` and `pairsDevTest.txt`. Prepare the model assets as for the demo, then run:

```powershell
$env:TEKIT_FACE_LFW = (Resolve-Path develop/tmp/face-lfw).Path
.\gradlew.bat -p face testDebugUnitTest --tests io.tekit.face.LfwBenchmarkTest --rerun-tasks --info
```

The benchmark reports detector and crop coverage and threshold results on scorable pairs. Set `TEKIT_FACE_LFW_PAIRS_PER_CLASS` to limit each pair class for a smoke run. LFW provides identity labels for still images. It supplies no presentation-attack labels, camera motion sequences, or measured yaw.

The optional multi-template benchmark uses the same LFW image directory. It deterministically selects 14 images per identity, builds a five-template enrollment from the first eight, and scores the final six against their own enrollment and every other enrollment. Run `testDebugUnitTest --tests io.tekit.face.LfwPoseBenchmarkTest --rerun-tasks --info` with the same environment. The development cohort uses the first 72 eligible identities in a seeded ordering and writes `pose-comparisons.csv`. Set `TEKIT_FACE_LFW_POSE_COHORT=held-out` to evaluate the remaining identities and write `pose-comparisons-held-out.csv`. These are image comparisons within LFW.

The debug demo's **Try pose-aware matching** option retains the maximum individual match score. For side views with a nearby group of pose-tagged templates, it also checks a normalized average of corroborating embeddings. New enrollments save pose hints alongside each encrypted embedding. Legacy templates remain usable through individual matching. The demo retains the same unlock threshold in both modes.

## Cross-pose alignment benchmark

The alignment benchmark uses a fixed frontal gallery, RetinaFace, MobileFaceNet, and a cosine threshold of 0.74. It compares the default five-point similarity crop, the same crop with the supplemental residual limit, a bounded eye-axis crop with independent vertical scale, and an eye-axis crop with bounded shear. The fallback comparison takes the best score from the default crop and the two eye-axis crops. Pose labels group the results. The crop variants estimate their geometry from RetinaFace landmarks.

- [Pointing’04 Head Pose Image Database](https://doi.org/10.6084/m9.figshare.5142466.v2) contains two series from each of 15 people. Extract the 30 person archives under one directory. Set `TEKIT_FACE_POINTING04` to that directory. The gallery is the frontal image from series 1. Series 2 supplies the probes. Positive tilt marks an upward head orientation relative to the fixed camera. Cite Gourier, Hall and Crowley, *Estimating Face Orientation from Robust Detection of Salient Facial Features*, Pointing 2004.
- [MAPIR Faces Dataset](https://doi.org/10.5281/zenodo.4311765) provides estimated pitch and yaw in degrees. Extract the archive and run `python face/tools/prepare_mapir_manifest.py <dataset-directory>` from the repository root. Set `TEKIT_FACE_MAPIR` to the generated manifest. The image closest to frontal per subject forms the gallery, and the other images are probes. The manifest can normalize a dataset's angle sign via `--pitch-sign`.

Run `testDebugUnitTest --tests io.tekit.face.PoseAlignmentBenchmarkTest --rerun-tasks --info` with the model assets prepared. Set either dataset environment variable to run the corresponding comparison. The benchmark writes CSV rows with detection coverage, owner scores, and impostor counts beside the data. Images with unavailable scores count as missed genuine acceptances when their owner is enrolled. The benchmark evaluates still-image recognition with liveness disabled.

## Camera metrics

**Add low angle** verifies the owner against the original templates twice, then guides a continuous turn to a low camera angle. Tap **Capture this angle** to collect at least eight live frames and save a consistent set of five to eight embeddings in the app's encrypted, no-backup storage. Those embeddings are separate from the original enrollment and bound to its current version. Unlock applies the same owner threshold to eligible supplemental and original templates. Replacing the original enrollment invalidates its supplemental set.

For an attended debug session, a trusted ADB host can authorize one low-angle enrollment attempt by writing an expiration time in Unix seconds to the app-private `no_backup/low-angle-approval` file. The demo consumes the file when **Add low angle** is pressed. Capture still requires two live frontal observations followed by a continuous face track. This approval applies to enrollment only.

The debug demo's **Sample metrics** control collects six numeric samples per view. Capture a centered frontal view, a frontal view low in the frame, a centered side view, and the side view from below. Move into position before tapping each capture button. The preview is hidden during sampling. With the owner enrolled, the sampler reports the first model gate that rejected a frame, detector confidence, normalized framing and pose measurements, alignment error, luminance, liveness score, and best cosine match against the local templates.

Sampling uses temporary frames. It writes numeric measurements to the `TekitFaceSample` log tag and leaves owner templates untouched. Within each view, it can also compare samples to the first capture that passes detection and liveness. That reference embedding stays in memory and is cleared when the capture finishes or stops. **Sample low angle** captures just the fourth view. Scores can be reported for a frame rejected by a gate when a diagnostic crop is possible. Those scores do not authorize a match.
