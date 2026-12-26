# Kintare Loki

Base each update on the latest unmojang/Loki master. Build one agent JAR.
Keep ServerRoutes and Discovery upstream. Advertise routes in serverRoutes
on the provider. Register service-specific transformers and hooks in Loki
according to the provider metadata. Honor the explicit javaagent URL.
Run ant test build before delivery.
