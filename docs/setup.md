# Local development setup

What you need depends on what you do. Gradle downloads itself through the wrapper.

| To | You need |
|---|---|
| Build and test the Java modules (`./gradlew build`) | **JDK 21**, **Git**, and **Docker** running (the control-plane and demo-producer tests start PostgreSQL and Kafka with Testcontainers) |
| Run the full stack (`docker compose up -d --build --wait`) | **Docker** with Compose v2 only; the images build the console and the jars themselves. See `docs/deploy/compose.md`. |
| Work on the web console or run the browser gate | **Node.js 24** (`console/`, `e2e/`) |

The engine alone (`./gradlew :engine:test`) still needs only JDK 21 and Git.

## Linux (Debian/Ubuntu)
```bash
sudo apt update && sudo apt install -y openjdk-21-jdk git
```
```bash
git clone https://github.com/SukhmanAulakh18/streamcore.git && cd streamcore
```
```bash
./gradlew build
```

## macOS
```bash
brew install openjdk@21 git
```
```bash
sudo ln -sfn "$(brew --prefix)/opt/openjdk@21/libexec/openjdk.jdk" /Library/Java/JavaVirtualMachines/openjdk-21.jdk
```
```bash
git clone https://github.com/SukhmanAulakh18/streamcore.git && cd streamcore && ./gradlew build
```
Note: on macOS, `fsync` does not flush the drive's write cache, so durability tests prove less there than on Linux (see `engine/storage-format.md`).

## Windows
Install **Eclipse Temurin 21** (`winget install EclipseAdoptium.Temurin.21.JDK`) and **Git for Windows**, then in PowerShell:
```powershell
git clone https://github.com/SukhmanAulakh18/streamcore.git; cd streamcore; .\gradlew.bat build
```
WSL2 with Ubuntu is recommended for the Docker-based parts.

## Everyday commands
```bash
./gradlew build
```
```bash
./gradlew :engine:test --tests '*RecoveryTest*'
```
```bash
./gradlew :engine:run --args="/tmp/streamcore-demo 10000"
```
```bash
./gradlew :engine:run --args="/tmp/streamcore-demo-pc 10000 page-cache"
```
Test reports: `engine/build/reports/tests/test/index.html`.

## Editor
IntelliJ IDEA (Community is fine): *Open* → select the `streamcore` folder → it imports the Gradle build. Set the project SDK to 21.
