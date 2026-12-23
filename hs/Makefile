SHELL := bash
.ONESHELL:
.SHELLFLAGS := -eu -o pipefail -c

GHC  ?= 9.12
MAIN ?= Main
EXE  := $(shell basename $(MAIN) .Main)

.PHONY: dev exe env pg

dev:
	ghciwatch --clear --no-interrupt-reloads \
		--command ghci-$(GHC) \
		--error-file ghcid.txt \
		--watch . \
		--reload-glob '**/*.cljs' \
		--reload-glob  '!dist-newstyle/**' \
		--restart-glob '!dist-newstyle/**' \
		--restart-glob '.ghc.environment.*' \
		--restart-glob Makefile \
		--after-startup-ghci 'Main.main' \
		--after-reload-ghci 'Main.main' \
		--test-ghci 'Todo.Test.tasty Todo.Test.testDB' \
		--test-ghci 'Todo.Test.tasty Todo.Test.testRoute' \
		--test-ghci 'Todo.Test.tasty Todo.Test.testRouteServant'

exe:
	mkdir -p .build && ln -sf .build .hiefiles && ln -sf .build .hifiles
	ghc-$(GHC) -threaded -rtsopts -isrc -outputdir .build -main-is $(MAIN) -o .build/$(EXE) $(MAIN)

env:
	rm .ghc.environment.*$(GHC)* || true
	cabal install -w ghc-$(GHC) --enable-documentation \
		--package-env . --lib \
		base relude containers stm-containers text template-haskell \
		aeson generic-data optics witch safe-wild-cards strict-wrapper \
		hasql hasql-pool pqi-native ihp-typed-sql postgresql-types \
		http-api-data http-media http-types ihp-hsx ihp-router lucid2 \
		servant servant-server wai wai-app-static wai-extra warp \
		co-log co-log-core fast-logger fx mtl io-classes io-sim \
		breakpoint nothunks rapid silently \
		tasty tasty-hunit tasty-html tasty-silver tasty-wai

pg:
	docker run --name postgres \
		-e POSTGRES_PASSWORD=$(PGPASSWORD) \
		-p 5432:5432 \
		-d postgres
