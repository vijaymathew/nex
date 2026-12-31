# Library Index

This section documents Nex libraries shipped under the repository `lib/` directory.

Unlike built-in runtime classes, these libraries may be platform-specific and must be loaded with `intern`.

## Categories

- [Audio Libraries](audio.md) - `audio/Sound` for short sound effects (loaded or generated tones), `audio/Music` for recorded tracks, `audio/Synth` for MIDI notes played live, `audio/Midi_Score` and `audio/Midi_Song` for music written in code or loaded from MIDI files, all working silently without a sound device
- [Data Libraries](data.md) - `data/Json` for JSON parsing and serialization, `data/Sexpr`, `data/Byte_Array` for packed byte buffers, `data/Result`/`data/Option` for error handling and optional values, and `data/Mutex` for exclusive access to a shared value across tasks
- [Graphics Libraries](graphics.md) - `graphics/Canvas` for 2D drawing in user coordinates, shown in a window or saved as an image, with mouse and keyboard input and pictures loaded from image files, plus `graphics/Color`, `graphics/Font`, `graphics/Key` and `graphics/Picture`
- [IO Libraries](io.md) - `io/Path`, `io/Directory`, `io/Text_File`, and `io/Binary_File` for filesystem and file I/O
- [Math Libraries](math.md) - `math/Random` for pseudo-random numbers that can be repeated from a seed, and `shuffle`, and `math/Big_Integer` for whole numbers of any size
- [Text Libraries](text.md) - `text/Regex` for reusable regular-expression matching and replacement
- [Time Libraries](time.md) - `time/Date_Time` and `time/Duration` for UTC timestamps and time spans
- [Networking Libraries](networking.md) - `Http_Client`, `Http_Server`, and TCP wrappers under `lib/net`

One library is loaded for you: `lang/Exception`, the [built-in exception
classes](exceptions.md), is interned automatically into any program that has a
`rescue` or names one of its classes.

## Conventions

- Library pages state their platform scope explicitly
- Load library classes with `intern path/Class_Name`
- `intern Class_Name` looks in the folder of the file it is written in, then in the folder `nex` was started from, then in `~/.nex/deps`
- `intern path/Class_Name` looks in `lib/path` under those two folders, then in Nex's own `lib/`, then in `~/.nex/deps`
