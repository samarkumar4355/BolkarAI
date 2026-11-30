# sherpa-onnx Android runtime

`app/libs/sherpa-onnx-2.0.3.aar` is based on the official v2.0.3 Android AAR from the sherpa-onnx project. It contains the official AAR classes and the `arm64-v8a` and `armeabi-v7a` native libraries; x86 libraries are excluded to keep the public Android APK smaller. The original release asset is available at https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar.

The runtime is licensed under Apache License 2.0; see [LICENSE](LICENSE). The wake-word model is downloaded once from the official sherpa-onnx `kws-models` release and is processed locally on-device.
