.PHONY: test repl clean

test:
	clojure -X:test

repl:
	clojure -M:test -r

clean:
	rm -rf target .cpcache
