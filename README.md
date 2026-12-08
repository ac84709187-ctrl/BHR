# Blocky 3D Story Video (Claude skill)

A skill for Claude that makes narrated, captioned story shorts with blocky toy characters in a 3D town, rendered entirely in code (Three.js + Remotion). No AI image or video generators.

Pipeline: 10 title ideas -> script -> your voice-over -> character sheets -> storyboard -> render -> quality review. You approve each step.

## Install
- **Claude desktop app:** Settings -> skills -> add `dist/blocky-3d-story-video.skill`.
- **Claude Code:** copy the `skill/` folder to `~/.claude/skills/blocky-3d-story-video/` (or `.claude/skills/` in a project).

Then start a session in an empty folder and say: `make a blocky story video`.

## Requirements
Node.js 18+, Python 3.10+, about 2 GB disk, internet for first setup.

## Layout
- `skill/` - skill source (SKILL.md, references/, template/)
- `dist/blocky-3d-story-video.skill` - ready-to-install package (a zip of `skill/`)
- `extra-sounds/` - 10 CC0 sound effects; sources in `extra-sounds/credits.json`. Copy into the studio's `sfx/` folder.
- `USER-GUIDE.txt` - the original walkthrough

## Rebuild the package
```
cd skill/.. && mkdir -p dist && (cd skill && zip -r ../dist/blocky-3d-story-video.skill .)
```
Note: the original package nests files under a `blocky-3d-story-video/` folder; keep that if you rebuild for the desktop app.

## Licence
No licence has been chosen yet; add a LICENSE file before sharing publicly. Sound effects in `extra-sounds/` are CC0. The 18 sounds bundled inside the skill come from the original author's own pack.
