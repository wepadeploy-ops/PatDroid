module github.com/example/pat-android/patmobile

go 1.26.0

require (
	github.com/adrg/xdg v0.5.3
	github.com/la5nta/pat v0.0.0
)

// Pat is vendored as a git submodule so the build is reproducible and
// local patches (if ever needed) stay visible. See ../README.md.
// golang.org/x/mobile is added by `go get golang.org/x/mobile/bind` (see build script).

replace github.com/la5nta/pat => ../third_party/pat
