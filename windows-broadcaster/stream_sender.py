import subprocess
import socket
import struct
import os
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

# ---------------- CONFIGURATION ----------------
VIDEO_DEVICE = "HP HD Camera"  

# Highest resolution this webcam support (changed the FR from 30 which potentially solved the shutter issue)
WIDTH, HEIGHT, FPS = 1280, 720, 30

DEST_IP = "224.1.1.1"     # Multicast address
DEST_PORT = 5000

# Same 32-byte AES-256 key matching your Android Kotlin code
AES_KEY = bytes.fromhex(
    "c3907d3568852b68a022004df068b9ce854e1ecb3e9d02558bbb2fdf0caf12e0"  # AES key generated where the same key is used in the app code
)

CHUNK_SIZE = 1300  # Increased chunk size from 1024 to reduce network overhead and CPU load on android app

# ---------------- FFMPEG CAPTURE + ENCODE PIPELINE ----------------
ffmpeg_cmd = [
    "ffmpeg",
    "-y",

    # THE LATENCY KILLERS: Stop FFmpeg from hoarding frames
    "-fflags", "nobuffer",      # Tells the input parser to instantly grab frames and not hold them in memory
    "-flags", "low_delay",      # Forces the internal FFmpeg machinery into a low-latency state

    "-f", "dshow", # Windows framework for accessing webcams (was v4l2 for linux)
    "-rtbufsize", "100M",     # 100 megabytes of real-time buffer to temporarily hold frames so the stream doesnt stutter
    "-vcodec", "mjpeg",       # Using the native hardware compressed supported resolution
    "-video_size", f"{WIDTH}x{HEIGHT}",
    "-framerate", str(FPS),
    "-i", f"video={VIDEO_DEVICE}",

    "-c:v", "libx264",          # Standard CPU-based H.264 video encoder
    "-pix_fmt", "yuv420p",      # Standard color pixel format (MJPEG gives an error)
    "-preset", "ultrafast",     # Instructs the CPU to compress the video as fast as physically possible. 
    "-tune", "zerolatency",
    
    "-threads", "1",            # Enough for 720p video, can be increased in case of 4K streaming, forces ffmpeg to use only one core
    "-x264opts", "slices=1",     # Matching the rule of 1 NAL unit = 1 Complete Picture from the app code
    "-g", "15",                 # Generates one recovery I-frame (refresh frame) every 15 frames (standard for live streaming)
    "-keyint_min", "15",        # Changed from 5 to smooth out the video a bit more (keyframes) and align with the frame generation
    "-b:v", "950k",      
    "-maxrate", "950k",         # Increased the maxrate from 500kbits to improve the video quality
    "-minrate", "800k",         # Set a limit on the minrate to ensure stability of bitrate
    "-bufsize", "500k",         # Set to almost half the maxrate which forces the encoder to calculate the speed limit instantly

    "-f", "h264",
    "-",
]

print(f"[INFO] Starting FFmpeg capture from '{VIDEO_DEVICE}'...")
# stdout handles the binary video stream, stderr routes FFmpeg logs to the console
ffmpeg_proc = subprocess.Popen(ffmpeg_cmd, stdout=subprocess.PIPE, bufsize=0)
# Instead of writing the captured webcam frames to the hard drive (which ffmpeg usually does when ran from a terminal), 
# the pipe streams the raw FFmpeg binary output directly into Python's memory space in real-time, 
# where we immediately encrypt it and send it over the UDP socket


# ---------------- UDP SOCKET SETUP ----------------
sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
# Windows allows IP_MULTICAST_TTL to ensure packets route properly over the local network
sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)

LOCAL_WIFI_IP = "192.168.18.79" # Windows IP here so the code knows where to send the packets from (can be changed as we switch locations)
sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(LOCAL_WIFI_IP))

aesgcm = AESGCM(AES_KEY)
seq_num = 0

print(f"[INFO] Encrypting and broadcasting to udp://{DEST_IP}:{DEST_PORT} ...")

HEADER_FMT = ">I12s"

try:
    while True:
        chunk = ffmpeg_proc.stdout.read(CHUNK_SIZE)
        if not chunk:
            break  # ffmpeg process ended

        nonce = os.urandom(12)  
        ciphertext = aesgcm.encrypt(nonce, chunk, None)  

        header = struct.pack(HEADER_FMT, seq_num, nonce)
        packet = header + ciphertext

        sock.sendto(packet, (DEST_IP, DEST_PORT))
        seq_num = (seq_num + 1) % (2**32)

except KeyboardInterrupt:
    print("\n[INFO] Stopping stream...")
finally:
    ffmpeg_proc.stdout.close()
    ffmpeg_proc.terminate()
    ffmpeg_proc.wait()
    sock.close()