# Real-Time Encrypted Video Streaming Pipeline

**Cybersecurity Internship Project**
**Author: Hamza Hamid**

## Overview

A secure, zero-latency live video streaming system bridging a Python-based broadcasting server and custom Android clients over a local network. This project focuses on the intersection of network engineering, applied cryptography, and performance optimization in congested Wi-Fi environments.

## Key Features

* **Hybrid Cryptography:** Utilizes RSA-2048 over TCP for secure key exchange and AES-GCM for real-time video payload encryption over multicast UDP.
* **Hardware-Accelerated Encoding:** Optimized H.264 video encoding pipelines using FFmpeg, applying strict Constant Bitrate (CBR) and NAL slicing to mitigate UDP packet loss.
* **Zero-Latency Android Decoding:** Custom Kotlin-based Android receiver that bypasses OS-level presentation clocks to interface directly with `MediaCodec`, achieving instant glass-to-glass rendering.

## Project Directory Structure

```text
Real-Time-Encrypted-Video-Streaming-Pipeline/
│
├── linux-broadcaster/               # Phase 2: Early Linux proof-of-concept scripts
│   ├── linux_poc_vlc.py             # OpenCV capture, unicast UDP, VLC playback
│   ├── linux_poc_multicast_mpv.py   # Multicast UDP, zero-latency tuning, mpv playback
│   └── requirements.txt             # Python dependencies (opencv-python)
│
├── windows-broadcaster/             # Phase 3 & 4: Windows native broadcaster scripts
│   ├── stream_sender.py             # Milestone 1: Static-key AES-256-GCM sender
│   ├── rsa_encryption.py            # Milestone 2: Hybrid RSA/AES sender (Production)
│   └── requirements.txt             # Python dependencies (cryptography, etc.)
│
├── android-receiver/                # Phase 5: Custom Kotlin Android Receiver Apps
│   ├── aes/                         # Milestone 1: Static AES-key receiver
│   │   └── app/src/main/.../MainActivity.kt
│   └── rsa/                         # Milestone 2: Production hybrid RSA/AES receiver
│       └── app/src/main/.../MainActivity.kt
│
├── docs/                            # Presentations and Project Documentation
│   ├── Week_1_Presentation.pptx     # Week 1 Progress Slides
│   ├── Week_2_Presentation.pptx     # Week 2 Progress Slides
│   ├── Week_3_Presentation.pptx     # Week 3 Progress Slides
│   └── Internship_Report_Hamza_Hamid.docx # Final Internship Report
│
├── .gitattributes                   # Git line-ending normalization config
├── .gitignore                       # Ignored files (.pem keys, build artifacts)
└── README.md                        # Project documentation and directory structure
```

> **Note:** Private `.pem` keys are strictly gitignored to maintain cryptographic integrity.

## Security Disclaimer

The aes milestone contains a hardcoded static key for demonstration and educational purposes only. The rsa milestone prints session keys to the console strictly for debugging and visibility during the internship presentation. Do not use these exact configurations in a production environment without integrating a secure secrets management system.
