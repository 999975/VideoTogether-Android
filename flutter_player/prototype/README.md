# Flutter + yl_player prototype

This is an isolated migration proof of concept. It intentionally builds a separate package ID (`org.videotogether.videotogether_flutter`) so it can be installed beside the existing Java/Media3 app.

The prototype validates the public `yl_player` Flutter API and Android native plugin on API 24+ devices. It currently includes URL playback, pause/resume, stop, and the native video surface.

The published `yl_player` package provides the playback view and playback API, but not an application control overlay. TVS's application-level control UI is not present in the public `TVBox-tvs` repository, so this prototype does not claim to reuse that private UI. Controls will be ported or recreated in Flutter only after the playback kernel builds and is tested.

Room synchronization, HLS relay, and the existing 512 MB cache remain in the stable Java app during this first phase. They are not yet migrated into this prototype.
