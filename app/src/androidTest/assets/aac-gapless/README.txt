The two files contain the same 45 AAC-LC packets of a one-second synthesized
stereo signal, encoded at 44.1 kHz with FFmpeg. The generated multitone has
a distinctive waveform for detecting individual sample positions across loops.

short-final-packet.m4a has 44 full 1,024-sample packet durations and a final
duration of 68. full-final-packet.m4a describes the last packet as 1,024 and
adjusts mdhd accordingly. Both retain the same 44,100-sample edit starting at
sample 1,024. Only four timing bytes differ in the entire container. SHA-256
of the identical mdat payload in both files:
2c19a7ea48b59d35ce1b9e655cd5f64e0872f0194995bc564018b132ba749ead
