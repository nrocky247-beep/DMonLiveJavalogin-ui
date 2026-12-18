import base64
import cv2
import numpy as np
import pytesseract
from datetime import datetime
from flask import Flask, render_template, request

app = Flask(__name__)

# Décommente et ajuste si Tesseract n'est pas dans le PATH Windows :
# pytesseract.pytesseract.tesseract_cmd = r"C:\Program Files\Tesseract-OCR\tesseract.exe"

cascade_path = cv2.data.haarcascades + "haarcascade_russian_plate_number.xml"
plate_cascade = cv2.CascadeClassifier(cascade_path)

recent_detections = []


def detect_plate(image):
    gray = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
    plates = plate_cascade.detectMultiScale(gray, scaleFactor=1.1, minNeighbors=4, minSize=(60, 20))

    for (x, y, w, h) in plates:
        roi = image[y:y + h, x:x + w]
        roi_gray = cv2.cvtColor(roi, cv2.COLOR_BGR2GRAY)
        raw_text = pytesseract.image_to_string(roi_gray, config="--psm 7")
        clean_text = "".join(ch for ch in raw_text if ch.isalnum()).upper()

        _, buffer = cv2.imencode(".png", roi)
        roi_base64 = base64.b64encode(buffer).decode("utf-8")

        if clean_text:
            return f"data:image/png;base64,{roi_base64}", clean_text

    return None, ""


@app.route("/", methods=["GET"])
def index():
    return render_template(
        "index.html",
        plate_img=None,
        result="",
        detections=recent_detections[:5]
    )


@app.route("/process", methods=["POST"])
def process():
    file = request.files.get("image")
    if not file or file.filename == "":
        return render_template(
            "index.html",
            plate_img=None,
            result="Aucune image envoyée",
            detections=recent_detections[:5]
        )

    img_bytes = np.frombuffer(file.read(), np.uint8)
    img = cv2.imdecode(img_bytes, cv2.IMREAD_COLOR)

    plate_img, text = detect_plate(img)
    now = datetime.now()

    if text:
        recent_detections.insert(0, {
            "plate": text,
            "time": now.strftime("%H:%M:%S"),
            "timestamp": now.strftime("%b %d, %Y %H:%M:%S"),
            "status": "Valid"
        })

    return render_template(
        "index.html",
        plate_img=plate_img,
        result=text or "Plaque non détectée",
        detections=recent_detections[:5]
    )


if __name__ == "__main__":
    app.run(host="127.0.0.1", port=5000, debug=True)
