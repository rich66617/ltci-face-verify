@echo off
chcp 65001 >nul
cd /d "%~dp0"

if not exist models mkdir models

echo Downloading YuNet (face detection) ...
curl -L --fail -o "models\face_detection_yunet_2023mar.onnx" "https://github.com/opencv/opencv_zoo/raw/main/models/face_detection_yunet/face_detection_yunet_2023mar.onnx"

echo Downloading SFace (face recognition) ...
curl -L --fail -o "models\face_recognition_sface_2021dec.onnx" "https://github.com/opencv/opencv_zoo/raw/main/models/face_recognition_sface/face_recognition_sface_2021dec.onnx"

echo Downloading MiniFASNetV2 (silent liveness) ...
curl -L --fail -o "models\MiniFASNetV2.onnx" "https://github.com/yakhyo/face-anti-spoofing/releases/download/weights/MiniFASNetV2.onnx"

echo Downloading MiniFASNetV1SE (silent liveness) ...
curl -L --fail -o "models\MiniFASNetV1SE.onnx" "https://github.com/yakhyo/face-anti-spoofing/releases/download/weights/MiniFASNetV1SE.onnx"

echo.
echo Verify SHA-256 (must match, otherwise the model may be a corrupted/partial download):
echo   MiniFASNetV2.onnx    B32929ADC2D9C34B9486F8C4C7BC97C1B69BC0EA9BEFEFC380E4FAAE4E463907
echo   MiniFASNetV1SE.onnx  EBAB7F90C7833FBCCD46D3A555410E78D969DB5438E169B6524BE444862B3676
echo.
certutil -hashfile "models\MiniFASNetV2.onnx" SHA256
certutil -hashfile "models\MiniFASNetV1SE.onnx" SHA256

echo.
dir /b models
echo Done.
pause
