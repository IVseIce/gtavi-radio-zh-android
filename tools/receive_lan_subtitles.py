#!/usr/bin/env python3
"""Display the app's UDP subtitles in a desktop window (Python 3 and Tk)."""

import argparse
import ipaddress
import json
import socket
import time
import tkinter as tk


PORT = 18765
MAX_BYTES = 1200


def decode(data):
    if len(data) > MAX_BYTES:
        return None
    try:
        cue = json.loads(data.decode("utf-8"))
    except (UnicodeError, ValueError, RecursionError):
        return None
    if not isinstance(cue, dict):
        return None
    sequence = cue.get("sequence")
    text = cue.get("text")
    source = cue.get("source", "")
    duration = cue.get("durationMs", 5000)
    if (type(sequence) is not int or sequence < 0 or not isinstance(text, str)
            or not isinstance(source, str) or type(duration) is not int):
        return None
    text, source = text.strip(), source.strip()
    content = "\n".join(line for line in (text, source if source != text else "") if line)
    try:
        content.encode("utf-8")
    except UnicodeError:
        return None
    return sequence, content, max(500, min(duration, 15000)) / 1000


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sender", required=True, type=ipaddress.IPv4Address, help="Android sender IPv4")
    parser.add_argument("--listen", default="0.0.0.0", type=ipaddress.IPv4Address, help="Local bind IPv4")
    parser.add_argument("--topmost", action="store_true", help="Keep the window above other desktop windows")
    args = parser.parse_args()

    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as receiver:
        receiver.bind((str(args.listen), PORT))
        receiver.setblocking(False)
        root = tk.Tk()
        root.title("局域网字幕")
        root.geometry("720x200")
        root["bg"] = "black"
        if args.topmost:
            root.attributes("-topmost", True)
        caption = tk.Label(root, bg="black", fg="white", font=("TkDefaultFont", 20), justify="center")
        caption.pack(expand=True, fill="both", padx=16, pady=12)
        def resize(event):
            if event.widget == root:
                caption.configure(wraplength=max(1, event.width - 32))

        root.bind("<Configure>", resize)

        last_sequence = -1
        expire_at = 0.0
        sender = str(args.sender)

        def poll():
            nonlocal last_sequence, expire_at
            now = time.monotonic()
            if expire_at and now >= expire_at:
                caption.configure(text="")
                expire_at = 0.0
            for _ in range(32):
                try:
                    payload, peer = receiver.recvfrom(65535)
                except BlockingIOError:
                    break
                if peer[0] != sender:
                    continue
                cue = decode(payload)
                if cue is None or cue[0] <= last_sequence:
                    continue
                last_sequence, text, duration = cue
                caption.configure(text=text)
                expire_at = now + duration if text else 0.0
            root.after(40, poll)

        poll()
        root.mainloop()


if __name__ == "__main__":
    main()
