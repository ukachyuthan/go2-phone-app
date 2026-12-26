#!/usr/bin/env bash
# Local stand-in for the robot's camera on 127.0.0.1:8551/video: 1280x720 H.264, with this laptop's clock in the picture.
cd "$(dirname "$0")/.."
tools/mtx/mediamtx test/mtx.yml & M=$!
trap 'kill $M' EXIT
sleep 1
~/miniconda3/envs/ffmpeg6/bin/ffmpeg -loglevel error -re -f lavfi -i testsrc2=size=1280x720:rate=15 \
  -vf "drawtext=text='%{localtime\:%T.%3N}':fontsize=110:x=300:y=300:box=1:boxcolor=white" \
  -c:v libx264 -preset ultrafast -tune zerolatency -g 15 -pix_fmt yuv420p -f rtsp -rtsp_transport tcp rtsp://127.0.0.1:8551/video
