.PHONY: all build run test clean

all: build

build:
	./build.sh

run: build
	java -jar dist/PICLR.jar

test: build
	rm -rf build/test-classes
	mkdir -p build/test-classes
	javac --release 17 -encoding UTF-8 -cp dist/PICLR.jar -d build/test-classes src/test/java/piclr/SmokeTest.java
	java -ea -cp dist/PICLR.jar:build/test-classes piclr.SmokeTest

clean:
	rm -rf build dist
