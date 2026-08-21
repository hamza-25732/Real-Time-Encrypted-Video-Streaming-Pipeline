import cv2
import subprocess
# Connect to webcam
cap = cv2.VideoCapture(0)
# CRITICAL VM FIX: Lower resolution to prevent virtual USB glitching
cap.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
# --- NETWORK CONFIGURATION ---
# IMPORTANT: Put your MOBILE DEVICE'S IP address here, not the VM's IP!
MOBILE_IP = "192.168.18.xxx"
PORT = "5000"
# The FFmpeg pipeline that encodes the raw OpenCV frames and blasts them over UDP
ffmpeg_cmd = [
    'ffmpeg',
    '-y',                     # Overwrite output
    '-f', 'rawvideo',         # Input format
    '-vcodec', 'rawvideo',
    '-pix_fmt', 'bgr24',      # OpenCV default color space
    '-s', '640x480',          # Frame size
    '-r', '20',               # Framerate
    '-i', '-',                # Read from stdin (Python pipe)
    '-c:v', 'libx264',        # H.264 Video Codec
    '-preset', 'ultrafast',   # Crucial for zero-latency streaming
    '-tune', 'zerolatency',   # Crucial for zero-latency streaming
    '-f', 'mpegts',           # Transport stream format VLC understands
    f'udp://{MOBILE_IP}:{PORT}'
]
print(f"[INFO] Broadcasting UDP stream directly to {MOBILE_IP}:{PORT}...")
# Boot up the FFmpeg system process
process = subprocess.Popen(ffmpeg_cmd, stdin=subprocess.PIPE)
while True:
    success, frame = cap.read()
    if not success:
        break
    # Blast the raw frame bytes directly into the UDP network pipeline
    process.stdin.write(frame.tobytes())
    # Display the raw video feed directly on the Ubuntu Laptop
    cv2.imshow("Raw VM Display", frame)
    if cv2.waitKey(1) & 0xFF == ord('q'):
        break
# Cleanup
cap.release()
process.stdin.close()
process.wait()
cv2.destroyAllWindows()
