# Laboratory Work 4: A Message Broker (Java)

One project, two parts:

| Part | Package | Programs | Needs |
|------|---------|----------|-------|
| 1: HTTP | `broker.http` | `HttpBroker`, `HttpPublisher`, `HttpSubscriber` | JDK 17+ only (no libraries) |
| 2: gRPC | `broker.grpc` | `GrpcBroker`, `GrpcPublisher`, `GrpcSubscriber`, `GrpcTopics` | JDK 17+, Maven (grpc-java + protoc, downloaded by Maven) |

Shared code (`broker.common`): `Json` (tiny JSON), `Message`, `MessageStore` (ids + disk),
`Hub` (queue + delivery task), `TokenStore` (tokens), `Log`.

```
src/main/proto/broker.proto          the gRPC contract (Part 2)
src/main/java/broker/common/         shared by both parts
src/main/java/broker/http/           Part 1
src/main/java/broker/grpc/           Part 2
tokens.json                          example tokens (Task 3)
```

## Build

### Part 1 without Maven (only the JDK)
```bash
mkdir -p out
javac -d out $(find src/main/java/broker/common src/main/java/broker/http -name '*.java')
```
(Windows PowerShell: `javac -d out (Get-ChildItem -Recurse src/main/java/broker/common,src/main/java/broker/http -Filter *.java).FullName`)

### Both parts with Maven
```bash
mvn -q package          # generates the gRPC code, compiles, copies libraries to target/lib
```
Classpath for the commands below: `CP="target/classes:target/lib/*"` (Windows: `CP="target/classes;target/lib/*"`).
For Part 1 built without Maven: `CP=out`.

## Run, Part 1 (HTTP)

```bash
# broker: port 8080, data in ./data, publishing open to everybody (Tasks 1, 2)
java -cp $CP broker.http.HttpBroker
# ... with tokens (Task 3)
java -cp $CP broker.http.HttpBroker --tokens tokens.json
# options: --port 8080  --data data  --tokens tokens.json

# subscribers (any number, any computer)
java -cp $CP broker.http.HttpSubscriber http://localhost:8080 grades

# publishers: every line you type is published
java -cp $CP broker.http.HttpPublisher http://localhost:8080 grades teacher
java -cp $CP broker.http.HttpPublisher http://localhost:8080 grades teacher teacher-secret-1   # with a token
```
On another computer use the IP of the broker instead of `localhost` (and open port 8080 in the firewall).

### Try it with curl
```bash
curl -i -X POST localhost:8080/topics/grades/messages -d '{"sender":"me","body":"hello"}'   # 202 (or 401 with tokens)
curl -N localhost:8080/topics/grades/stream                                                  # the open answer
curl localhost:8080/topics
curl -i -X POST -H 'Authorization: Bearer ana-secret-2' localhost:8080/topics/grades/messages -d '{"body":"x"}'   # 403
```

## Run, Part 2 (gRPC)

```bash
java -cp $CP broker.grpc.GrpcBroker                       # port 50051; add --tokens tokens.json for Task 3
java -cp $CP broker.grpc.GrpcSubscriber localhost:50051 grades
java -cp $CP broker.grpc.GrpcPublisher  localhost:50051 grades teacher [token]
java -cp $CP broker.grpc.GrpcTopics     localhost:50051
```
(Run the two brokers one at a time, or give one of them another `--data` folder.)

## Tokens file (Task 3)
```json
{ "tokens": [ { "token": "teacher-secret-1", "name": "teacher", "topics": ["grades", "news"] } ] }
```
`"*"` in `topics` means every topic. With a good token the sender of the message is the *name of the token*.

## Log
Every request and every delivery is a line on the screen and in `broker.log`:
`time EVENT client=... topic=... id=... result=...`

## Git
```bash
git init && git add . && git commit -m "Lab 4: message broker"
git remote add origin <your-repo-url> && git push -u origin main
```
