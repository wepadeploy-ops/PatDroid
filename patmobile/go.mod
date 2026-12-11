module github.com/example/pat-android/patmobile

go 1.26.0

require (
	github.com/adrg/xdg v0.5.3
	github.com/la5nta/pat v0.0.0
	github.com/la5nta/wl2k-go v1.0.2
)

require (
	dario.cat/mergo v1.0.2 // indirect
	github.com/adhocore/gronx v1.20.5 // indirect
	github.com/albenik/go-serial/v2 v2.6.1 // indirect
	github.com/aymerick/douceur v0.2.0 // indirect
	github.com/bndr/gotabulate v1.1.3-0.20170315142410-bc555436bfd5 // indirect
	github.com/clipperhouse/uax29/v2 v2.7.0 // indirect
	github.com/creack/goselect v0.1.3 // indirect
	github.com/fsnotify/fsnotify v1.10.1 // indirect
	github.com/gorilla/css v1.0.1 // indirect
	github.com/gorilla/mux v1.8.1 // indirect
	github.com/gorilla/websocket v1.5.4-0.20240701034025-d67f41855da4 // indirect
	github.com/harenber/Pat-PTB v0.0.1-beta1 // indirect
	github.com/harenber/ptc-go/v2 v2.2.4 // indirect
	github.com/hashicorp/go-version v1.9.0 // indirect
	github.com/howeyc/crc16 v0.0.0-20171223171357-2b2a61e366a6 // indirect
	github.com/kelseyhightower/envconfig v1.4.0 // indirect
	github.com/mattn/go-runewidth v0.0.31 // indirect
	github.com/microcosm-cc/bluemonday v1.0.27 // indirect
	github.com/n8jja/Pat-Vara v1.2.0 // indirect
	github.com/paulrosania/go-charset v0.0.0-20190326053356-55c9d7a5834c // indirect
	github.com/pd0mz/go-maidenhead v1.0.0 // indirect
	github.com/peterh/liner v1.2.3 // indirect
	github.com/spf13/pflag v1.0.10 // indirect
	go.uber.org/multierr v1.11.0 // indirect
	golang.org/x/image v0.49.0 // indirect
	golang.org/x/mobile v0.0.0-20261210021432-8278c22f72ca // indirect
	golang.org/x/mod v0.44.0 // indirect
	golang.org/x/net v0.65.0 // indirect
	golang.org/x/sync v0.25.0 // indirect
	golang.org/x/sys v0.51.0 // indirect
	golang.org/x/term v0.49.0 // indirect
	golang.org/x/tools v0.54.0 // indirect
)

// Pat is vendored as a git submodule so the build is reproducible and
// local patches (if ever needed) stay visible. See ../README.md.
// golang.org/x/mobile is added by `go get golang.org/x/mobile/bind` (see build script).

replace github.com/la5nta/pat => ../third_party/pat

tool golang.org/x/mobile/cmd/gobind
