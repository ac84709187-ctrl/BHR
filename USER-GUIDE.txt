BLOCKY 3D STORY VIDEO - a skill for Claude
===========================================

Makes narrated, captioned story shorts with blocky toy characters in a 3D town, rendered entirely in code on your own
computer. No AI image or video generators are used. Claude runs the whole production with you, step by step:

  10 title ideas -> script -> your voice-over -> character sheets -> storyboard -> render -> quality review

You approve each step before the next one starts.


WHAT IS IN THIS ZIP
-------------------
  blocky-3d-story-video.skill   the skill itself (install this)
  extra-sounds/                 10 public-domain sound effects (rain, fire, thunder, crowds ...) with their credits
  README.txt                    this file


WHAT YOU NEED
-------------
  - The Claude desktop app (the Code tab) or Claude Code, on Windows, macOS or Linux
  - Node.js 18 or newer            https://nodejs.org
  - Python 3.10 or newer           https://www.python.org
  - About 2 GB of free disk space and an internet connection for the first setup
    (it downloads the video libraries, a headless browser of about 130 MB and a speech model)


HOW TO INSTALL
--------------
  1. In the Claude desktop app, open Settings, go to the skills section, and add  blocky-3d-story-video.skill
     (in Claude Code: unzip the .skill file - it is an ordinary zip - into your  .claude/skills  folder).
  2. Start a new session in an empty folder and say:   make a blocky story video
  3. The first time, Claude creates a "studio" folder and sets everything up. Let it finish; it takes a few minutes.
  4. Optional: copy the files from  extra-sounds  into the studio's  sfx  folder, so rain, fire and crowd sounds are
     there from the start. Otherwise Claude will offer to download them when a story needs them.


HOW A VIDEO IS MADE
-------------------
  1. Claude offers 10 titles. You pick one.
  2. Claude writes the script (about 2 minutes long) and checks it. You approve or ask for changes.
  3. You record or generate the voice-over and give Claude the file. Claude checks its pace and pauses.
  4. Claude shows the character sheets. You approve.
  5. Claude shows the storyboard: one frame per shot. You approve.
  6. Claude mixes the sound and asks before rendering. A 2-minute video takes roughly 20 to 30 minutes to render.
  7. Claude scores the result and notes what to improve in the next video.

Background music: give Claude a music file (or a video to take the audio from). Make sure you have the right to use it.


GOOD TO KNOW
------------
  - Everything runs on your computer. The only downloads are the setup libraries and, if you agree, free sound effects.
  - The quality review compares your video with the measured style of one reference short. If you have such a
    reference video of your own, Claude will ask for it; without one the review still works from the built-in numbers.
  - Each studio keeps its own "lessons" file, so the videos improve from one to the next.
  - The 18 short sounds inside the skill (pops, whooshes, risers ...) come from the original author's own sound pack.
    The 10 sounds in  extra-sounds  are public domain (CC0); see  extra-sounds/credits.json  for where each came from.
