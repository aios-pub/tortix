# tortix build entry points. Run `make help` for the list.
#
# Everything runs on an Apple Silicon Mac with Docker and the Android NDK. The JDK is
# not installed system-wide: `make jdk` downloads a Temurin 17 into .tooling/ if
# Android Studio's bundled JDK is too old for the Android Gradle Plugin.

SHELL := /bin/bash
ROOT := $(patsubst %/,%,$(dir $(abspath $(lastword $(MAKEFILE_LIST)))))
JDK   := $(ROOT)/.tooling/jdk/Contents/Home
SDK   ?= $(HOME)/Android/Sdk
VERSION ?= 0.1.0
VARIANT ?= desktop
# Debian mirror for everything that runs apt inside containers, e.g.
# MIRROR=https://mirrors.ustc.edu.cn/debian (deb.debian.org is slow from some places).
MIRROR ?=

.PHONY: help jdk init proot rootfs images all test smoke clean dist apk

help:
	@echo "make jdk       download JDK 17 into .tooling/ (needed for apk)"
	@echo "make init       build tortix-init (Linux arm64) and package it as dist/deb/*.deb"
	@echo "make proot      build proot for Android arm64 and install it into the app"
	@echo "make rootfs     build the $(VARIANT) Debian 13 image (VARIANT=base|desktop|dev)"
	@echo "make images     build all three images"
	@echo "make apk        build android/app/build/outputs/apk/debug/app-debug.apk"
	@echo "make test       run the tortix-init unit tests on this Mac"
	@echo "make smoke      verify an image and tortix-init inside an arm64 Debian container"
	@echo "make all        init proot rootfs apk"
	@echo "make dist       collect everything into dist/"

jdk:
	@test -x "$(JDK)/bin/java" || { \
		mkdir -p $(ROOT)/.tooling/jdk-dl $(ROOT)/.tooling/jdk; \
		curl -sSL -o $(ROOT)/.tooling/jdk-dl/jdk.tar.gz \
			"https://api.adoptium.net/v3/binary/latest/17/ga/mac/aarch64/jdk/hotspot/normal/eclipse"; \
		tar -xzf $(ROOT)/.tooling/jdk-dl/jdk.tar.gz -C $(ROOT)/.tooling/jdk --strip-components 1; }
	@$(JDK)/bin/java -version 2>&1 | head -1

init:
	MIRROR="$(MIRROR)" $(ROOT)/linux-userland/tortix-init/build.sh

proot:
	$(ROOT)/runtime/proot/build.sh --install

rootfs:
	VERSION=$(VERSION) MIRROR="$(MIRROR)" $(ROOT)/rootfs/build.sh $(VARIANT)

images:
	$(MAKE) rootfs VARIANT=base
	$(MAKE) rootfs VARIANT=desktop
	$(MAKE) rootfs VARIANT=dev

apk: jdk
	cd $(ROOT)/android && JAVA_HOME=$(JDK) ./gradlew assembleDebug testDebugUnitTest --console=plain
	@ls -la $(ROOT)/android/app/build/outputs/apk/debug/app-debug.apk

test:
	cargo test --manifest-path $(ROOT)/linux-userland/tortix-init/Cargo.toml

smoke:
	$(ROOT)/scripts/smoke.sh $(ROOT)/dist/tortix-debian13-desktop-arm64-$(VERSION).tar.zst

all: init proot rootfs apk

dist: init proot images apk
	@mkdir -p $(ROOT)/dist
	@cp $(ROOT)/android/app/build/outputs/apk/debug/app-debug.apk $(ROOT)/dist/tortix-$(VERSION).apk
	@cd $(ROOT)/dist && shasum -a 256 *.apk *.tar.zst deb/*.deb > SHA256SUMS
	@echo "dist/ ready:" && ls -la $(ROOT)/dist $(ROOT)/dist/deb

clean:
	rm -rf $(ROOT)/dist $(ROOT)/android/app/build $(ROOT)/linux-userland/tortix-init/target
