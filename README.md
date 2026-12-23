# AKHM

Zero-Termux, offline ARM64 Android solo LLM loader & chat app.
Built with a custom C++20 JNI engine (`use_mmap = false`, no FUSE segfaults).

## Build APK from Your Phone (No PC Needed)

1. Go to https://github.com/new and create a new repo named `AKHM`.
2. Upload/extract all files from this ZIP into the repo root (make sure `.github/workflows/build-apk.yml` is at the root).
3. Open the **Actions** tab → **Build AKHM APK** → wait ~5 minutes for green check.
4. Download **AKHM-debug-apk** artifact, unzip, tap `app-debug.apk` to install.

## Run

1. Open **AKHM**.
2. Tap **LOAD** and pick your `.gguf` file (it copies once into private app storage for crash-free speed).
3. Chat offline. Default engine settings: `ctx=4096`, `temp=0.1`, `top_k=50`, `repeat_penalty=1.1`, `threads=auto(2–4 big cores)`.
