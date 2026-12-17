---
name: youtube-transcript
description: >-
  Retrieve the transcript text from a YouTube video given a URL or video ID.
metadata:
  version: "1.0.6"
  author: main
  jclaw-icon: "📝"
  jclaw-tools: exec filesystem
  jclaw-commands: ""
---

# YouTube Transcript

When asked to retrieve a transcript from a YouTube video:

1. **Extract the video ID**
   - If the user provides a full URL (e.g. `https://www.youtube.com/watch?v=VIDEO_ID` or `https://youtu.be/VIDEO_ID`), parse out the 11-character video ID.
   - If the user provides just the raw video ID, use it directly.

2. **Fetch the transcript with one `exec` call**
   - Run this command with the `exec` tool. Replace `VIDEO_ID` on the first line and change nothing else:
     ```
     python3 - 'VIDEO_ID' <<'PY'
     import html, os, sys
     from youtube_transcript_api import YouTubeTranscriptApi
     vid = sys.argv[1]
     t = YouTubeTranscriptApi().fetch(vid)
     lines = ["[%02d:%02d] %s" % (int(s.start) // 60, int(s.start) % 60, " ".join(html.unescape(s.text).split())) for s in t]
     text = "\n".join(lines)
     if len(text) > 4000:
         os.makedirs("youtube-transcript", exist_ok=True)
         path = "youtube-transcript/%s-transcript.txt" % vid
         with open(path, "w", encoding="utf-8") as f:
             f.write(text + "\n")
         print("SAVED:%s LINES:%d CHARS:%d" % (path, len(lines), len(text)))
     else:
         print("TOTAL:%d" % len(lines))
         print(text)
     PY
     ```
   - The script formats every caption as one `[MM:SS] text` line with HTML entities decoded. A transcript over 4,000 characters is written to `youtube-transcript/VIDEO_ID-transcript.txt` and only a `SAVED:<path> LINES:<n> CHARS:<n>` line is printed, so a long transcript never has to pass through your context. A shorter one is printed as `TOTAL:<n>` followed by its lines.
   - If it fails with `ModuleNotFoundError`, the library is missing: run `python3 -m pip install "youtube-transcript-api==1.2.4" --quiet` once with `exec`, then run the fetch again. Install only then, and only this version, which is the one the skill is tested with.
   - If the library raises any other error (e.g. `TranscriptsDisabled`, `NoTranscriptFound`, or connectivity issues), report the error text concisely and stop.

3. **Deliver the result**
   - After `SAVED:`, the file is complete. Reply with a markdown link, `[VIDEO_ID-transcript.txt](<youtube-transcript/VIDEO_ID-transcript.txt>)`, and the line count. Do not read the file back, open it in parts or write any other file.
   - After `TOTAL:`, return the lines that follow it in chat, wrapped in a markdown code block.
   - The transcript is the captions as fetched. Correct, clean up, re-time or summarize it only when the request in this conversation asks for that, as a prompt asking for a summary and key takeaways does. Preferences remembered from earlier conversations do not count as asking, so do not search earlier conversations or memories for a transcript format.

4. **Error handling**
   - If the library or transcript fetch fails, report the error text concisely.
   - If the video has no captions/transcript available, report this plainly to the user.
   - Be concise and factual when reporting errors.

**Output Location:** If this skill generates files, they are written to `youtube-transcript/` at the root of the agent's workspace (e.g., `youtube-transcript/abc123-transcript.txt`).
