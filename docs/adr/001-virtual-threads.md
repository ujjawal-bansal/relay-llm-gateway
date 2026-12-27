# 001 · Stream on Java 25 virtual threads

**Accepted.** Use Spring MVC, the Servlet response writer and the JDK HTTP client. A request occupies one virtual thread. Reading the next upstream line waits until the preceding downstream frame is flushed. This keeps the request's budget hold, placeholder dictionary and provider state together.

The four upstream protocols have different end markers. Each adapter decodes the provider's text and usage frames into a common stream. A timeout covers response headers and the body. A client disconnect closes the response body on the next failed flush.

A reactive implementation can also support many open requests. The blocking interfaces of JDBC, Jedis and the SDK-free HTTP adapters made an imperative pipeline easier to inspect. Virtual threads still need file descriptors, connection pools, memory for responses and a bounded request size. The benchmark measures a particular machine and load profile.

Retry one eligible route on throttling, a timeout, a transport error or a 5xx before the first content delta. A midstream failure emits an error and omits the success terminator. Replaying from another model after output has started would silently corrupt the response.
