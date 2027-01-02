SHELL := bash
.ONESHELL:
.SHELLFLAGS := -eu -o pipefail -c

AIHC ?= aihc
MAIN ?= Main
# ghc-lib-parser's optimised archive has an aihc codegen mismatch that breaks
# the Template Haskell splice image link, so keep dependencies unoptimised.
AIHC_DEP_OPTS ?= --dependency-optimization 0

.PHONY: dev watch exe env pg

watch: dev

dev: env
	@command -v entr >/dev/null || { echo "entr is required for make dev" >&2; exit 1; }
	set +e
	while :; do
		find src test static scripts hs.cabal cabal.project Makefile -type f | entr -n -r -d ./scripts/dev.sh
		rc=$${PIPESTATUS[1]}
		case $$rc in
			1|2) ;;  # file removed / directory altered: regenerate the watch list
			*) exit $$rc ;;
		esac
	done

exe:
	@mkdir -p build
	$(AIHC) build . --executable $(MAIN) -o build $(AIHC_DEP_OPTS)

env:
	$(AIHC) build . --only-dependencies $(AIHC_DEP_OPTS)

pg:
	docker run --name postgres \
		-e POSTGRES_PASSWORD=$(PGPASSWORD) \
		-p 5432:5432 \
		-d postgres
