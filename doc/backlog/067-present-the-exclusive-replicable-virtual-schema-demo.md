# Present the Exclusive Replicable Virtual Schema Demo

**Milestone:** OS-1

## Goal

The Rewind Bank demo of `route-reads-and-run-the-exclusive-replicable-virtual-schema-demo` becomes a presentation and a
video without a voiceover, and runs on AWS with Amazon S3 by the maintainer's own run (maintainer, 2026-12-27: "confirm all").

## Design (proposed, to be confirmed with the maintainer)

* **Own the story, then let AI make the pictures (maintainer, 2026-12-17):** the slides come from the demo script with
  few words per slide, presenter notes, and only the project's own Mermaid and C4 diagrams in one style guide,
  generated with the pptx skill and reviewed by the maintainer; the video is a recorded terminal session without a voiceover:
  captions taken from the demo script carry the narration, in a subtitle file, with animations generated as code from
  the project's diagrams after their licences are checked; no synthetic voice or avatar; the repository keeps the
  sources, not large rendered files (maintainer, 2026-12-27: "provide demo without voice over").
* **The run on AWS is the maintainer's:** the user guide gives the instructions to run the demo with Amazon S3, and
  the maintainer runs them with their own credentials; no test or agent loads, reads, or uses cloud credentials.

## Dependencies

* `route-reads-and-run-the-exclusive-replicable-virtual-schema-demo`

## Acceptance Criteria

* The slides and the video are generated from the demo script; the video has no voiceover, and its captions carry the
  narration.
* The user guide's instructions run the demo on AWS with Amazon S3, as the maintainer confirms.

## Trace Targets

* None: a presentation of the demo, with no product behaviour of its own.

## Tasks

- [ ] Generate the slides from the demo script, and review them with the maintainer.
- [ ] Record the terminal session as a video with the script's captions.
- [ ] Write the AWS instructions for the maintainer to run.
