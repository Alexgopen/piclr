CARGO ?= cargo
RELEASE_BINARY := target/release/piclr

.PHONY: all build run

all: build

build:
	CARGO_ENCODED_RUSTFLAGS="--remap-path-prefix=$(CURDIR)=." $(CARGO) build --release --offline --locked --features tauri

run: build
	./$(RELEASE_BINARY)
