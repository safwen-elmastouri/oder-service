# Order Service — Detailed Documentation

## 1. Overview

The **Order Service** is a Spring Boot microservice that manages customer orders in an
e‑commerce platform. It is one service inside a larger microservices ecosystem (customer,
product, payment, notification services, an API gateway, a config server, and a Eureka
discovery server).

Its central responsibility is the **order‑placement workflow**: validating a customer,
reserving/purchasing products, persisting the order and its line items, requesting payment,
and publishing an order‑confirmation event to Kafka so a downstream service can notify the
customer.

| Attribute            | Value                                             |
|----------------------|---------------------------------------------------|
| Group / Artifact     | `com.alibou` / `order`                            |
| Version              | `0.0.1-SNAPSHOT`                                   |
| Java version         | 17                                                |
| Spring Boot          | 3.2.5                                             |
| Spring Cloud         | 2023.0.1                                           |
| Base package         | `com.alibou.ecommerce`                             |
| Application name     | `order-service`                                   |
| Container port       | 8070 (exposed in Dockerfile)                       |

---

## 2. Technology Stack

| Concern                | Technology                                                   |
|------------------------|--------------------------------------------------------------|
| Web / REST             | `spring-boot-starter-web` (Spring MVC)                       |
| Persistence            | `spring-boot-starter-data-jpa` + PostgreSQL driver          |
| Validation             | `spring-boot-starter-validation` (Jakarta Bean Validation)  |
| API documentation      | `springdoc-openapi-starter-webmvc-ui` 2.5.0 (Swagger UI)    |
| Messaging              | `spring-kafka` (producer)                                    |
| Service‑to‑service     | `spring-cloud-starter-openfeign` + `RestTemplate`           |
| Config management       | `spring-cloud-starter-config` (Config Server client)        |
| Service discovery      | `spring-cloud-starter-netflix-eureka-client`                |
| Observability          | Actuator + Micrometer Tracing (Brave) + Zipkin reporter     |
| Boilerplate reduction  | Lombok 1.18.38                                               |
| Testing                | `spring-boot-starter-test`                                   |

---

## 3. Architecture

### 3.1 Position in the ecosystem

```
                         ┌─────────────────┐
                         │  Config Server  │  (localhost:8888)
                         └────────┬────────┘
                                  │ pulls config
                                  ▼
   Client ──► API Gateway ──► ORDER-SERVICE ──► Eureka (discovery)
   (JWT)      (validates      │  │  │
              JWT)            │  │  └──► Kafka topic "order-topic" ──► Notification svc
                             │  └─────► Product Service  (RestTemplate /products/purchase)
                             │  ├─────► Customer Service (Feign  /customers/{id})
                             │  └─────► Payment Service  (Feign  /payments)
                             ▼
                        PostgreSQL
```

The service calls other services **back through the gateway**, which requires a JWT on every
request. Because of this, all outbound clients forward the caller's `Authorization` header
(see [§7 Security / token forwarding](#7-security--token-forwarding)).

### 3.2 Package layout

```
com.alibou.ecommerce
├── OrderApplication.java          # Boot entry point (@EnableJpaAuditing, @EnableFeignClients)
├── config/
│   ├── FeignClientConfig.java     # Forwards Authorization header on Feign calls
│   ├── RestTemplateConfig.java    # RestTemplate bean + Authorization forwarding interceptor
│   └── KafkaOrderTopicConfig.java # Declares the "order-topic" Kafka topic
├── order/                         # Order aggregate (entity, controller, service, mapper, DTOs)
├── orderline/                     # OrderLine child entity (per-product line items)
├── customer/                      # Feign client + DTO for Customer Service
├── payment/                       # Feign client + DTO for Payment Service
├── product/                       # RestTemplate client + DTOs for Product Service
├── kafka/                         # OrderProducer + OrderConfirmation event payload
├── exception/                     # BusinessException (domain error)
└── handler/                       # GlobalExceptionHandler + ErrorResponse
```

The code follows a **feature‑by‑feature (package‑by‑feature)** layout rather than
layer‑by‑layer. Each feature package holds its own entity, DTOs, mapper, repository, service,
and controller.

---

## 4. Domain Model

### 4.1 `Order` — table `customer_order`

| Field              | Type            | Notes                                                       |
|--------------------|-----------------|-------------------------------------------------------------|
| `id`               | `Integer`       | PK, `@GeneratedValue`                                        |
| `reference`        | `String`        | `unique = true, nullable = false` — business order reference|
| `totalAmount`      | `BigDecimal`    | Order total                                                 |
| `paymentMethod`    | `PaymentMethod` | Stored as `EnumType.STRING`                                 |
| `customerId`       | `String`        | ID of the customer (from Customer Service)                  |
| `orderLines`       | `List<OrderLine>` | `@OneToMany(mappedBy = "order")`                          |
| `createdDate`      | `LocalDateTime` | `@CreatedDate`, `updatable = false, nullable = false`       |
| `lastModifiedDate` | `LocalDateTime` | `@LastModifiedDate`, `insertable = false`                   |

Auditing timestamps are populated automatically thanks to
`@EnableJpaAuditing` (on `OrderApplication`) + `@EntityListeners(AuditingEntityListener.class)`.

> Note: the table is named `customer_order` because `order` is a reserved SQL keyword.

### 4.2 `OrderLine` — table `customer_line`

| Field       | Type      | Notes                                        |
|-------------|-----------|----------------------------------------------|
| `id`        | `Integer` | PK, `@GeneratedValue`                         |
| `order`     | `Order`   | `@ManyToOne`, join column `order_id`         |
| `productId` | `Integer` | Product being ordered                        |
| `quantity`  | `double`  | Quantity ordered                             |

### 4.3 `PaymentMethod` (enum)

`PAYPAL`, `CREDIT_CARD`, `VISA`, `MASTER_CARD`, `BITCOIN`

---

## 5. REST API

Two controllers are exposed. Interactive docs are available at **`/swagger-ui.html`**
(springdoc).

### 5.1 `OrderController` — base path `/api/v1/orders`

| Method | Path                | Description          | Request body   | Response          |
|--------|---------------------|----------------------|----------------|-------------------|
| POST   | `/api/v1/orders`    | Create a new order   | `OrderRequest` | `200` → `Integer` (new order id) |
| GET    | `/api/v1/orders`    | List all orders      | —              | `200` → `List<OrderResponse>` |
| GET    | `/api/v1/orders/{order-id}` | Get one order by id | —       | `200` → `OrderResponse` (404 if missing) |

### 5.2 `OrderLineController` — base path `/api/v1/order-lines`

| Method | Path                                   | Description                      | Response |
|--------|----------------------------------------|----------------------------------|----------|
| GET    | `/api/v1/order-lines/order/{order-id}` | List all lines for a given order | `200` → `List<OrderLineResponse>` |

### 5.3 DTOs

**`OrderRequest`** (validated on create)

| Field           | Type                    | Validation                                            |
|-----------------|-------------------------|-------------------------------------------------------|
| `id`            | `Integer`               | —                                                     |
| `reference`     | `String`                | —                                                     |
| `amount`        | `BigDecimal`            | `@Positive`                                           |
| `paymentMethod` | `PaymentMethod`         | `@NotNull`                                            |
| `customerId`    | `String`                | `@NotNull`, `@NotEmpty`, `@NotBlank`                  |
| `products`      | `List<PurchaseRequest>` | `@NotEmpty` (at least one product)                    |

**`PurchaseRequest`**: `productId` (`@NotNull`), `quantity` (`@Positive`).

**`OrderResponse`**: `id`, `reference`, `amount`, `paymentMethod`, `customerId`
(serialized with `@JsonInclude(NON_EMPTY)`).

**`OrderLineResponse`**: `id`, `productId`, `quantity`.

**`PurchaseResponse`** (returned by Product Service): `productId`, `name`, `description`,
`price`, `quantity`.

---

## 6. Order‑Placement Workflow

The core logic lives in `OrderService.createOrder(...)`, annotated `@Transactional`.
The sequence is:

```
1. Validate customer   → CustomerClient.findCustomerById(customerId)
                           └─ if absent → BusinessException("...No customer exists...")
2. Purchase products   → ProductClient.purchaseProducts(products)   [RestTemplate → product-service]
3. Persist order       → OrderRepository.save(mapper.toOrder(request))
4. Persist order lines → for each product: OrderLineService.saveOrderLine(...)
5. Request payment     → PaymentClient.requestOrderPayment(paymentRequest)  [Feign]
6. Publish event       → OrderProducer.sendOrderConfirmation(OrderConfirmation) → Kafka "order-topic"
7. Return              → new order id (Integer)
```

The Kafka `OrderConfirmation` payload carries: `orderReference`, `totalAmount`,
`paymentMethod`, the full `CustomerResponse`, and the list of `PurchaseResponse` products —
enough for a notification service to email the customer without further lookups.

---

## 7. Security / Token Forwarding

The gateway enforces JWT authentication on **every** call, including internal
service‑to‑service calls this service makes while handling a request. To avoid `401`s on
those outbound calls, the caller's own `Authorization` header is transparently forwarded:

- **`FeignClientConfig`** registers a `RequestInterceptor` bean that copies the incoming
  request's `Authorization` header onto every outbound Feign request (used by
  `CustomerClient` and `PaymentClient`).
- **`RestTemplateConfig`** adds a `ClientHttpRequestInterceptor` that does the same for the
  `RestTemplate` used by `ProductClient`.

Both read the current request via `RequestContextHolder` and no‑op if there is no active
servlet request (e.g. a background thread).

---

## 8. Outbound Clients

| Client          | Mechanism    | Target (default URL)                                  | Purpose                     |
|-----------------|--------------|-------------------------------------------------------|-----------------------------|
| `CustomerClient`| Feign        | `${application.config.customer-url:http://localhost:8222/api/v1/customers}` | Look up customer by id |
| `PaymentClient` | Feign        | `${application.config.payment-url:http://localhost:8222/api/v1/payments}`   | Request payment for order |
| `ProductClient` | RestTemplate | `${application.config.product-url:http://localhost:8222/api/v1/products}`    | Purchase products (`POST /purchase`) |

Default URLs point at `localhost:8222`, which is the **API gateway** port.

> ⚠️ **Known naming quirk:** `PaymentClient` is declared with
> `@FeignClient(name = "product-service", ...)` even though it targets the payment endpoint.
> Because an explicit `url` is set, the `name` is only used as the client bean identifier, so
> requests still go to the payment URL — but the mismatched name is misleading and worth
> correcting to `payment-service`.

---

## 9. Messaging (Kafka)

- **Topic:** `order-topic`, declared as a `NewTopic` bean in `KafkaOrderTopicConfig`
  (default partitions/replicas).
- **Producer:** `OrderProducer` builds a Spring `Message<OrderConfirmation>` with the topic
  header and sends it via `KafkaTemplate<String, OrderConfirmation>`.
- **Payload:** `OrderConfirmation` (see §6).

---

## 10. Error Handling

`GlobalExceptionHandler` (`@RestControllerAdvice`) maps exceptions to HTTP responses:

| Exception                            | HTTP status              | Body                                   |
|--------------------------------------|--------------------------|----------------------------------------|
| `EntityNotFoundException`            | `404 NOT FOUND`          | plain message string                   |
| `MethodArgumentNotValidException`    | `400 BAD REQUEST`        | `ErrorResponse{ errors: {field→msg} }` |
| `BusinessException`                  | `400 BAD REQUEST`        | plain message string                   |
| `FeignException`                     | mirrors upstream status* | `ErrorResponse{ error: message }`      |

\* For `FeignException`, the upstream status is resolved; if it can't be resolved it falls
back to `500 INTERNAL SERVER ERROR`.

`BusinessException` is a Lombok `@Data` `RuntimeException` carrying a single `msg` field
(exposed via `getMsg()`).

`ErrorResponse` is a record wrapping `Map<String, String> errors`.

---

## 11. Configuration

### 11.1 `application.yml`

```yaml
spring:
  config:
    import: optional:configserver:http://localhost:8888   # Config Server (optional)
  application:
    name: order-service
```

Most runtime configuration is expected to come from the **Config Server** (datasource,
Kafka bootstrap servers, Eureka URL, Zipkin endpoint, and the `application.config.*-url`
properties for the outbound clients). The local defaults baked into the clients allow the
service to run standalone against a gateway at `localhost:8222`.

### 11.2 Externalized properties referenced in code

| Property                          | Default                                      |
|-----------------------------------|----------------------------------------------|
| `application.config.customer-url` | `http://localhost:8222/api/v1/customers`     |
| `application.config.payment-url`  | `http://localhost:8222/api/v1/payments`      |
| `application.config.product-url`  | `http://localhost:8222/api/v1/products`      |

---

## 12. Build & Run

### 12.1 Local (Maven wrapper)

```bash
# Build
./mvnw clean package            # Windows: mvnw.cmd clean package

# Run tests only
./mvnw test

# Run the app
./mvnw spring-boot:run
```

Prerequisites for a full run: PostgreSQL, a Kafka broker, the Config Server (`:8888`),
Eureka, and the gateway (`:8222`) — or supply the equivalent properties directly.

### 12.2 Docker

The multi‑stage `Dockerfile` builds with Maven (Temurin 17) and runs on a JRE image:

```bash
docker build -t order-service .
docker run -p 8070:8070 order-service
```

The container exposes port **8070**.

---

## 13. Observability

- **Actuator** endpoints via `spring-boot-starter-actuator`.
- **Distributed tracing** via Micrometer Tracing (Brave bridge) with spans reported to
  **Zipkin** (`zipkin-reporter-brave`). Trace context propagates across the Feign/RestTemplate
  calls, letting you follow an order across services.

---

## 14. Testing

`OrderApplicationTests` is the default Spring Boot `@SpringBootTest` context‑load smoke test.
There is currently no unit/integration coverage of `OrderService`, the controllers, or the
clients — a natural area to expand.

---

## 15. Notes & Improvement Opportunities

- **`PaymentClient` name mismatch** — declared as `product-service` (see §8); rename to
  `payment-service` for clarity.
- **Transactional boundary vs. external calls** — `createOrder` performs remote calls
  (product purchase, payment) inside a DB `@Transactional` method. A failure after the DB
  save but during payment leaves a persisted order with no successful payment; consider a
  saga / outbox pattern or compensating actions.
- **`amount` vs. persisted `totalAmount`** — the Kafka event and payment use
  `request.amount()` directly rather than a server‑recomputed total from product prices;
  worth validating the amount against `purchasedProducts` to prevent client‑supplied totals.
- **Test coverage** — add service‑ and controller‑level tests.
- **Embedded repo** — the `claude-talk-to-figma-mcp` folder is committed as a nested git
  repository (gitlink); its files are not tracked by this repo.
```

