FROM eclipse-temurin:21-jdk-jammy

WORKDIR /app

COPY . .

RUN javac PlateServer.java

ENV PORT=8080
EXPOSE 8080

CMD ["java", "PlateServer"]
