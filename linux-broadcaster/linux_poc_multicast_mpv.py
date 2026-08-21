import cv2
import subprocess
# Connect to webcam
cap = cv2.VideoCapture(0)
# --- CRITICAL VM & LATENCY FIXES ---
cap.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)  # Kills the OpenCV hardware buffer
# --- NETWORK CONFIGURATION ---
MOBILE_IP = "224.1.1.1"  # Multicast address so anyone on the Wi-Fi can view it
PORT = "5000"
# --- THE ZERO-LATENCY FFMPEG PIPELINE ---
ffmpeg_cmd = [
    'ffmpeg',
    '-y',
    '-f', 'rawvideo',
    '-vcodec', 'rawvideo',
    '-pix_fmt', 'bgr24',
    '-s', '640x480',
    '-r', '20',
    '-i', '-',

    # Video Codec
    '-c:v', 'libx264',

    # Mobile Hardware Decoder Fix
    '-pix_fmt', 'yuv420p',

    # Zero Latency Tuning
    '-preset', 'ultrafast',
    '-tune', 'zerolatency',

    # Keyframe Drops Fix (Full frame every 0.5 seconds)
    '-g', '10',
    '-keyint_min', '10',

    # Network Buffer & Wi-Fi Fragmentation Fixes
    '-b:v', '1M',
    '-maxrate', '1M',
    '-bufsize', '100k',       # Starves the encoder buffer
    '-f', 'mpegts',
    '-flush_packets', '1',    # Forces immediate network push
    '-pkt_size', '1316',      # strict MTU limit

    f'udp://{MOBILE_IP}:{PORT}'
]
print(f"[INFO] Broadcasting ultra-low latency UDP stream to {MOBILE_IP}:{PORT}...")
# Boot up the FFmpeg system process
process = subprocess.Popen(ffmpeg_cmd, stdin=subprocess.PIPE)
while True:
    success, frame = cap.read()
    if not success:
        break
    # Blast the raw frame bytes directly into the UDP network pipeline
    process.stdin.write(frame.tobytes())
    process.stdin.flush()  # Instantly flushes the Python-to-Linux pipe
    # Display the raw video feed directly on the Ubuntu Laptop
    cv2.imshow("Raw VM Display", frame)
    if cv2.waitKey(1) & 0xFF == ord('q'):
        break
# Cleanup
cap.release()
process.stdin.close()
process.wait()
cv2.destroyAllWindows()
