# Pedidos360 — Backend

Plataforma logística que centraliza la gestión de pedidos, catálogo de productos, notificaciones, auditoría de eventos de negocio y reportería operacional, mediante una arquitectura de microservicios Spring Boot con autenticación corporativa federada (Azure AD) y mensajería asíncrona dual (clúster Kafka 3x3 + clúster RabbitMQ de dos nodos), más los microservicios administradores de ambos brokers.

Este repositorio contiene el backend completo. El frontend (Angular 18 + MSAL) vive en un repositorio separado: [`pedidos360-frontend`](https://github.com/meninaaa/pedidos360-frontend).

## Arquitectura

| Servicio | Puerto | Responsabilidad |
|---|---|---|
| `ms-pedidos360-bff` | 8080 | Entrada HTTP para el cliente, propaga el JWT entrante y reenvía hacia los microservicios internos vía `RestTemplate`. |
| `ms-pedidos360-orders` | 8081 | CRUD de pedidos, máquina de estados, coordinación de descuento de stock contra `catalog`, integración de pagos con Transbank Webpay Plus, productor de eventos Kafka (`OrderEventDTO`) y comandos RabbitMQ. |
| `ms-pedidos360-catalog` | 8082 | CRUD de productos, control de stock, expone el endpoint interno de descuento usado por `orders`. |
| `ms-pedidos360-notify` | 8083 | Consumidor de RabbitMQ para el envío de notificaciones (sin base de datos propia). |
| `ms-pedidos360-audit` | 8084 | Consume eventos `OrderEventDTO` desde Kafka, valida su estructura y los persiste como registro inmutable de auditoría en `audit_logs`. |
| `ms-pedidos360-report` | 8085 | Consume eventos `OrderEventDTO` de Kafka, los persiste en `report_logs` y calcula KPIs (ventas, pedidos activos, lead time y top productos) a partir del histórico. |
| `ms-pedidos360-rabbit_admin` | 8086 | **Microservicio administrador de RabbitMQ.** API REST para crear colas, exchanges y bindings y eliminar colas y exchanges del clúster, con validación de entrada. Acceso restringido al rol `Admin`. |
| `ms-pedidos360-kafka_admin` | 8087 | **Microservicio administrador de Kafka.** API REST sobre `AdminClient` para listar, crear, modificar y eliminar tópicos y consultar consumer groups y lag del clúster. Acceso restringido al rol `Admin`. |
| Oracle XE | 1521 (1522 en el host) | Base de datos, una instancia por servicio que la requiere (aislamiento de dominio). |
| Kafka + Zookeeper (3x3) | 9092, 9093, 9094 / 29092–29094 interno | Event streaming de eventos de negocio desplegado como clúster de 3 brokers y 3 zookeepers (`kafka-ui` en puerto 8090). |
| RabbitMQ (`rabbit1`, `rabbit2`) | 5672 y 5673 (AMQP) / 15672 y 15673 (consola) | Mensajería de comandos de trabajo, desplegada como clúster de dos nodos. |

## Diagramas

### Arquitectura general

```mermaid
graph LR
    FE["Angular 18 + MSAL<br/>(repo frontend)"] -->|JWT Bearer| GW["AWS API Gateway<br/>HTTP API + JWT Authorizer"]
    GW --> BFF["ms-pedidos360-bff :8080"]
    BFF --> ORD["ms-pedidos360-orders :8081"]
    BFF --> CAT["ms-pedidos360-catalog :8082"]
    BFF --> AUD["ms-pedidos360-audit :8084"]
    BFF --> REP["ms-pedidos360-report :8085"]
    BFF -->|solo Admin| ADM["ms-pedidos360-rabbit_admin :8086"]
    BFF -->|solo Admin| KADM["ms-pedidos360-kafka_admin :8087"]
    KADM -->|administra tópicos y grupos| KAFKA[("Clúster Kafka<br/>3 ZK + 3 Brokers")]
    ORD -->|PUT reduce-stock| CAT
    ORD -->|orders.events + audit.timeline| KAFKA
    KAFKA --> AUD
    KAFKA --> REP
    ORD -->|cmd.direct / email.send| MQ[("Clúster RabbitMQ<br/>rabbit1 + rabbit2")]
    MQ --> NOT["ms-pedidos360-notify"]
    ADM -->|crea / elimina colas, exchanges, bindings| MQ
    ORD -->|create / commit| TBK["Transbank Webpay Plus"]

    AZ["Azure AD / Entra ID"] -.->|emite JWT| FE
    GW -.->|valida issuer/audience| AZ
    KADM -.->|valida issuer/audience| AZ
    ORD --> DB1[("Oracle")]
    CAT --> DB2[("Oracle")]
    AUD --> DB3[("Oracle")]
    REP --> DB4[("Oracle")]
```

### Secuencia: creación y pago de un pedido

```mermaid
sequenceDiagram
    actor Cliente
    participant FE as Angular
    participant BFF as ms-bff
    participant ORD as ms-orders
    participant CAT as ms-catalog
    participant K as Kafka
    participant TBK as Transbank

    Cliente->>FE: Crear pedido
    FE->>BFF: POST /api/bff/orders (JWT)
    BFF->>ORD: POST /api/orders (JWT)
    ORD->>ORD: createOrder() -> estado CREADO
    ORD->>K: publicarEventoKafka() -> OrderEventDTO a orders.events + audit.timeline
    ORD-->>FE: 201 Created

    Cliente->>FE: Pagar
    FE->>BFF: POST /api/bff/payments/create (JWT)
    BFF->>ORD: POST /api/payments/create (JWT)
    ORD->>TBK: POST /transactions
    TBK-->>ORD: url + token_ws
    ORD-->>FE: url + token_ws
    FE->>TBK: Form POST (redirección)
    TBK-->>Cliente: Formulario de pago

    Cliente->>TBK: Ingresa tarjeta
    TBK->>ORD: POST /api/payments/commit (sin JWT)
    ORD->>TBK: PUT /transactions/{token}
    TBK-->>ORD: status AUTHORIZED
    ORD->>ORD: updateOrderStatus(ACEPTADO)
    ORD->>CAT: PUT reduce-stock
    ORD->>K: publicarEventoKafka() -> OrderEventDTO
    ORD-->>Cliente: Redirect /payment-result
```

### Topología de mensajería

```mermaid
graph TB
    subgraph Kafka["Kafka (clúster 3x3)"]
        T1["orders.events<br/>(3 part. / RF 3)"] --> REP["ms-report (report-group)"]
        T2["audit.timeline<br/>(3 part. / RF 3)"] --> AUD["ms-audit (audit-group)"]
        REP -.3 reintentos.-> DLT1["orders.events.DLT"]
        AUD -.3 reintentos.-> DLT2["audit.timeline.DLT"]
        KADM["ms-kafka_admin :8087"] -.administra.-> T1
        KADM -.administra.-> T2
    end
    subgraph RabbitMQ["RabbitMQ (clúster rabbit1 + rabbit2)"]
        EXD["cmd.direct"] -->|email.send| Q1["q.cmd.email"]
        EXD -->|kitchen.ticket| Q2["q.cmd.kitchen"]
        EXD -->|invoice.gen| Q3["q.cmd.invoice"]
        EXT["cmd.topic"] -->|"email.*"| Q1
        EXT -->|"kitchen.#"| Q2
        EXT -->|"invoice.*"| Q3
        Q1 --> NOT["ms-notify y ms-orders"]
        Q2 --> NOT
        Q3 --> NOT
        Q1 -.NACK / TTL / límite.-> DLX["cmd.dead.dlx"]
        Q2 -.-> DLX
        Q3 -.-> DLX
        DLX --> D1["q.cmd.email.dlq"]
        DLX --> D2["q.cmd.kitchen.dlq"]
        DLX --> D3["q.cmd.invoice.dlq"]
        ADM["ms-rabbit_admin :8086"] -.administra.-> EXD
    end
```

## Flujo principal de un pedido

1. El cliente llama a `ms-pedidos360-bff` con un token JWT emitido por Azure AD.
2. El BFF reenvía la petición hacia `ms-pedidos360-orders`, propagando el header `Authorization`.
3. `OrderController.crearPedido(...)` recibe el request y delega en `OrderService.createOrder(...)`.
4. `createOrder(...)` persiste el pedido en estado `CREADO`, publica el evento tipado correspondiente y encola una notificación.
5. Al cambiar de estado vía `PUT /{id}/status`, `OrderController.cambiarEstado(...)` valida la transición (no se puede `DESPACHADO` sin pasar antes por `ACEPTADO`/`EN_PREPARACION`) y delega en `OrderService.updateOrderStatus(...)`.
6. Si el nuevo estado es `ACEPTADO`, `coordinarDescuentoStock(...)` llama de forma síncrona a `ms-pedidos360-catalog` (`PUT /api/catalog/products/{id}/reduce-stock`), propagando el JWT original extraído del `HttpServletRequest`.
7. Cada cambio de estado dispara `publicarEventoKafka(...)`, que construye un `OrderEventDTO` (incluyendo los ítems `OrderItemDTO`) y lo envía a dos tópicos: `orders.events` y `audit.timeline`.
8. `ReportEventListener` (`ms-pedidos360-report`) consume `orders.events` y `AuditEventListener` (`ms-pedidos360-audit`) consume `audit.timeline`, cada uno con su propio `group-id` (`report-group`, `audit-group`). Ambos reintentan con backoff acotado ante un fallo y, si persiste, el mensaje pasa al tópico `.DLT` correspondiente.

Las transiciones de estado válidas son: `CREADO → ACEPTADO → EN_PREPARACION → DESPACHADO → ENTREGADO / CANCELADO`.

## Kafka

Kafka se usa para publicar hechos de negocio ya ocurridos (un pedido fue creado, un pedido cambió de estado), que son consumidos de forma independiente por auditoría y reportería sin acoplar al productor con sus consumidores.

### Clúster 3x3

Desplegado como un clúster de 3 nodos Zookeeper y 3 brokers Kafka, con contenedor de inicialización (`kafka-init`) y consola `kafka-ui`:

| Componente | Contenedores | Puertos Host |
|---|---|---|
| Zookeeper (3 nodos) | `zookeeper-1-pedidos360`, `zookeeper-2-pedidos360`, `zookeeper-3-pedidos360` | 2181, 2182, 2183 |
| Brokers (3 nodos) | `kafka-1-pedidos360`, `kafka-2-pedidos360`, `kafka-3-pedidos360` | 9092, 9093, 9094 |
| Kafka-UI | `kafka-ui-pedidos360` | 8090 |

### Tópicos

Los tópicos principales se declaran explícitamente con 3 particiones, factor de replicación 3 y política de retención (`retention.ms`) mediante `KafkaTopicConfig` y el contenedor `kafka-init`:

| Tópico | Particiones / Réplicas | Productor | Consumidor | Uso |
|---|---|---|---|---|
| `orders.events` | 3 / RF 3 | `ms-pedidos360-orders` | `ms-pedidos360-report` (`report-group`) | Fuente para el cálculo de KPIs: ventas totales, pedidos activos, lead time promedio y top productos. |
| `audit.timeline` | 3 / RF 3 | `ms-pedidos360-orders` | `ms-pedidos360-audit` (`audit-group`) | Timeline inmutable de trazabilidad de pedidos. |
| `audit.timeline.DLT` / `orders.events.DLT` | 3 / RF 3 | Spring Kafka (`@RetryableTopic`) | `@DltHandler` | Aislamiento de mensajes con payload inválido o errores tras los reintentos configurados. |

### Publicación

El método `publicarEventoKafka(Order order)` en `OrderService.java` mapea la orden y sus ítems al contrato tipado `OrderEventDTO` (`OrderItemDTO`) y lo envía vía `KafkaTemplate<String, OrderEventDTO>` usando el ID del pedido como key:

```java
kafkaTemplate.send("orders.events", String.valueOf(order.getId()), eventDto);
kafkaTemplate.send("audit.timeline", String.valueOf(order.getId()), eventDto);
```

Se invoca desde `createOrder(...)` (al crear un pedido) y desde `updateOrderStatus(...)` (en cada transición de estado).

### Consumo y separación de responsabilidades

Los listeners de infraestructura están desacoplados de los servicios de dominio:

**`ms-pedidos360-audit`** — `AuditEventListener` recibe el `OrderEventDTO` desde `audit.timeline` (`group-id: audit-group`) con `@RetryableTopic` y `@DltHandler`, delegando el procesamiento en `AuditConsumerService`. Valida la integridad del evento, extrae `eventType` y `actor` (o `SYSTEM` por defecto), recorta el JSON a 3.900 caracteres por el límite de la columna en Oracle y lo persiste vía `AuditLogRepository`.

**`ms-pedidos360-report`** — `ReportEventListener` recibe el `OrderEventDTO` desde `orders.events` (`group-id: report-group`) con `@RetryableTopic` y `@DltHandler`, delegando en `ReportMetricsService`. Persiste cada evento como `OrderEventLog` en `report_logs` y actualiza en memoria los contadores agregados mediante `aplicarEvento(...)`:

- `CREADO` → incrementa `pedidosActivos`.
- `ENTREGADO` → decrementa `pedidosActivos`, suma a `ventasTotales`, calcula el lead time (`Duration` entre creación y entrega) y acumula unidades vendidas por producto (top-productos).
- `CANCELADO` → decrementa `pedidosActivos`.

Al arrancar, `@PostConstruct reconstruirEstadoDesdeBaseDeDatos()` relee `report_logs` y reproduce los eventos en orden para reconstruir KPIs y ranking de productos tras un reinicio.

### Configuración

```yaml
spring:
  kafka:
    bootstrap-servers: ${SPRING_KAFKA_BOOTSTRAP_SERVERS:kafka-1:29092,kafka-2:29093,kafka-3:29094}
    producer:
      key-serializer: org.apache.kafka.common.serialization.StringSerializer
      value-serializer: org.springframework.kafka.support.serializer.JsonSerializer
    consumer:
      group-id: report-group   # o audit-group, según el servicio
      auto-offset-reset: earliest
      key-deserializer: org.springframework.kafka.support.serializer.ErrorHandlingDeserializer
      value-deserializer: org.springframework.kafka.support.serializer.ErrorHandlingDeserializer
      properties:
        spring.deserializer.key.delegate.class: org.apache.kafka.common.serialization.StringDeserializer
        spring.deserializer.value.delegate.class: org.springframework.kafka.support.serializer.JsonDeserializer
        spring.json.value.default.type: com.pedidos360.<servicio>.dto.OrderEventDTO
        spring.json.use.type.headers: false
```

## Microservicio administrador de Kafka (`ms-pedidos360-kafka_admin`)

Servicio independiente (puerto **8087**) que administra tópicos y consumer groups del clúster Kafka usando `AdminClient` de Apache Kafka. Todas sus rutas requieren un token JWT válido de Azure AD con rol `Admin` / `Administrador`. Los tópicos del flujo de negocio (`orders.events`, `audit.timeline` y sus `.DLT`) están protegidos contra eliminación (HTTP 403).

### Operaciones expuestas (`/api/kafka-admin`)

| Operación | Método HTTP | Ruta |
|---|---|---|
| Listar tópicos | `GET` | `/api/kafka-admin/topics` |
| Ver detalle y configuración de un tópico | `GET` | `/api/kafka-admin/topics/{topicName}` |
| Crear tópico (particiones, réplicas y configs) | `POST` | `/api/kafka-admin/topics` |
| Actualizar configuración / particiones de un tópico | `PUT` (o `PATCH`) | `/api/kafka-admin/topics/{topicName}` (alias `/config`) |
| Eliminar tópico | `DELETE` | `/api/kafka-admin/topics/{topicName}` |
| Listar consumer groups | `GET` | `/api/kafka-admin/consumer-groups` |
| Ver estado, miembros y lag de un grupo | `GET` | `/api/kafka-admin/consumer-groups/{groupId}` |

## RabbitMQ

RabbitMQ transporta comandos dirigidos a una acción concreta (por ejemplo, "enviar este email"), a diferencia de Kafka, que transporta hechos de dominio que varios consumidores pueden leer de forma independiente.

### Clúster de dos nodos

RabbitMQ se despliega como un clúster de dos nodos definido en `infra/apps/compose.yml`:

| Nodo | Contenedor | AMQP | Management UI |
|---|---|---|---|
| `rabbit1` | `rabbit1-pedidos360` | 5672 | 15672 |
| `rabbit2` | `rabbit2-pedidos360` | 5673 | 15673 |

Ambos nodos comparten la misma `RABBITMQ_ERLANG_COOKIE`. `rabbit1` expone un healthcheck (`rabbitmq-diagnostics ping`) y `rabbit2` espera a que esté sano antes de ejecutar `stop_app` → `join_cluster rabbit@rabbit1` → `start_app`. Para comprobar el estado del clúster:

```bash
docker exec rabbit1-pedidos360 rabbitmqctl cluster_status
```

o desde el Management UI (`http://<host>:15672`, pestaña *Overview* → *Nodes*), donde deben aparecer los dos nodos en ejecución.

Al unirse al clúster, `rabbit2` aplica la policy `ha-colas` (`^q[.]`, `ha-mode: all`, sincronización automática), que replica en ambos nodos las colas `q.*`. Los microservicios se conectan con `SPRING_RABBITMQ_ADDRESSES=rabbit1-pedidos360:5672,rabbit2-pedidos360:5672`, de modo que si cae un nodo el cliente se reconecta al otro. El archivo independiente `infra/mq/compose.yml` levanta este mismo clúster de dos nodos.

### Topología declarada

La topología se declara en una única clase `@Configuration` (`RabbitMQConfig`, en `ms-pedidos360-notify`), separada de la lógica de negocio, con beans `Exchange`, `Queue` y `Binding`.

**Exchanges**

| Exchange | Tipo | Uso |
|---|---|---|
| `cmd.direct` | direct | Ruteo exacto por routing key. |
| `cmd.topic` | topic | Ruteo por patrones (`email.*`, `kitchen.#`, `invoice.*`). |
| `cmd.dead.dlx` | direct | Dead-letter exchange: recibe los mensajes rechazados o descartados. |

**Colas y bindings**

| Cola principal | Binding direct | Binding topic | DLQ |
|---|---|---|---|
| `q.cmd.email` | `email.send` | `email.*` | `q.cmd.email.dlq` |
| `q.cmd.kitchen` | `kitchen.ticket` | `kitchen.#` | `q.cmd.kitchen.dlq` |
| `q.cmd.invoice` | `invoice.gen` | `invoice.*` | `q.cmd.invoice.dlq` |

Cada cola principal declara `x-dead-letter-exchange: cmd.dead.dlx` y como `x-dead-letter-routing-key` su misma routing key, con la que `cmd.dead.dlx` la enlaza a su DLQ.

### Productores y consumidores

El método `enviarNotificacionRabbitMQ(...)` en `OrderService.java` publica comandos de tipo `EMAIL_NOTIFICATION` en el exchange `cmd.direct` con la routing key `email.send`:

```java
rabbitTemplate.convertAndSend("cmd.direct", "email.send", envelope);
```

Se invoca al crear un pedido y en las transiciones a `ACEPTADO` y `DESPACHADO`. El envelope sigue el formato estándar:

```json
{
  "type": "EMAIL_NOTIFICATION",
  "eventId": "uuid",
  "timestamp": "2026-09-13T18:24:18",
  "traceId": "uuid",
  "correlationId": "123",
  "payload": { "mensaje": "El estado de su pedido #123 cambió a: ACEPTADO" }
}
```

`ms-pedidos360-notify` agrupa sus consumidores en `NotificationListener`, con un `@RabbitListener` sobre cada cola de comandos (`q.cmd.email`, `q.cmd.kitchen` y `q.cmd.invoice`).

### Confirmación y manejo de errores

Cada consumidor recibe el `Channel` y el `Message` y confirma de forma explícita (ACK manual):

| Situación | Comportamiento |
|---|---|
| Procesamiento correcto | `channel.basicAck(deliveryTag, false)`. |
| Error al procesar | Hasta 3 intentos con espera creciente; si persiste, `channel.basicNack(deliveryTag, false, false)`: rechazo sin requeue, por lo que el mensaje es enrutado por el DLX (`cmd.dead.dlx`) a la DLQ de su cola. |
| Mensaje en una DLQ | `ms-notify` consume `q.cmd.*.dlq`, **registra en el log** el mensaje no entregado (cola de origen, motivo, nº de rechazos y cuerpo), lo traslada a la cola de estacionamiento `q.cmd.parking` (evidencia revisable en el Management UI) y confirma con ACK. |

## Microservicio administrador de RabbitMQ (`ms-pedidos360-rabbit_admin`)

Servicio independiente (puerto **8086**) que administra la topología del clúster RabbitMQ sin necesidad de entrar al Management UI ni de redeployar los demás servicios. Se conecta al clúster mediante `SPRING_RABBITMQ_HOST` y delega la lógica en `RabbitAdminService`, que usa `RabbitAdmin` de Spring AMQP para declarar y eliminar recursos.

### Responsabilidades

- Crear colas, exchanges (`direct` y `topic`) y bindings.
- Eliminar colas y exchanges existentes.
- Validar la entrada antes de tocar el broker: un nombre vacío o una configuración inválida se rechaza con **HTTP 400** y un mensaje claro, y no se crea ningún recurso.
- Restringir todas las operaciones al rol `Admin`.

### Operaciones expuestas

La API REST del administrador cuelga de `/api/admin/rabbit` (el frontend la consume a través del BFF en `/api/bff/rabbit-admin/**`). Todas las rutas exigen JWT válido con rol `Admin` / `Administrador` (`SecurityConfig`): sin token responde 401 y con otro rol 403.

| Operación | Método HTTP | Ruta |
|---|---|---|
| Listar colas (mensajes listos / sin ACK, consumidores, nodo) | `GET` | `/api/admin/rabbit/queues` |
| Crear una cola (opcional: dead-letter exchange, routing key, TTL) | `POST` | `/api/admin/rabbit/queues` |
| Eliminar una cola | `DELETE` | `/api/admin/rabbit/queues/{name}` |
| Listar exchanges | `GET` | `/api/admin/rabbit/exchanges` |
| Crear un exchange (`direct`, `topic` o `fanout`) | `POST` | `/api/admin/rabbit/exchanges` |
| Eliminar un exchange | `DELETE` | `/api/admin/rabbit/exchanges/{name}` |
| Listar bindings | `GET` | `/api/admin/rabbit/bindings` |
| Crear un binding (exchange, cola y routing key) | `POST` | `/api/admin/rabbit/bindings` |
| Eliminar un binding | `DELETE` | `/api/admin/rabbit/bindings?exchange=&queue=&routingKey=` |

Ejemplos de cuerpo:

```json
{ "name": "q.pedidos.nueva", "deadLetterExchange": "cmd.dead.dlx", "deadLetterRoutingKey": "pedidos.nueva" }
{ "name": "ex.eventos", "type": "topic" }
{ "exchange": "ex.eventos", "queue": "q.pedidos.nueva", "routingKey": "pedidos.*" }
```

Validaciones: nombre vacío, caracteres no permitidos o tipo de exchange inválido responden **HTTP 400** sin tocar el broker. Los recursos de la topología base (`cmd.direct`, `cmd.topic`, `cmd.dead.dlx`, `q.cmd.*`) no pueden eliminarse (HTTP 409). Los listados se obtienen del Management API (`RABBITMQ_MANAGEMENT_URL`).

### Métricas de monitoreo (Management UI)

| Métrica | Dónde verla | Por qué importa |
|---|---|---|
| Colas activas | *Queues* | Confirma que la topología declarada existe. |
| Mensajes pendientes (*Ready* / *Unacked*) | *Queues* | Un crecimiento sostenido indica consumidores lentos o caídos. |
| Consumidores | *Queues* → detalle de cola | Una cola sin consumidores acumula mensajes. |
| Mensajes en DLQ | `q.cmd.*.dlq` | Cada mensaje allí es un fallo no recuperable que requiere revisión. |

## Pagos — Transbank Webpay Plus

`WebpayController.java` en `ms-pedidos360-orders` integra el ambiente de **integración (sandbox)** de Webpay Plus REST:

| Endpoint | Método | Autenticación | Descripción |
|---|---|---|---|
| `/api/payments/create` | `POST` | JWT (usuario autenticado) | Inicia la transacción contra Transbank y devuelve `url` + `token_ws`. |
| `/api/payments/commit` | `GET` / `POST` | **Pública, sin JWT** | Recibida desde el retorno de Transbank; confirma la transacción y, si fue `AUTHORIZED`, invoca `OrderService.updateOrderStatus(orderId, ACEPTADO)`. |

## API expuesta por el BFF (`/api/bff`)

| Método | Ruta | Rol requerido | Descripción |
|---|---|---|---|
| `GET` | `/api/bff/orders` | Admin, Operador, Cliente | Resuelve automáticamente el listado según rol (`/orders`, `/orders/pending` o `/orders/me`). |
| `GET` | `/api/bff/orders/pending` | Admin, Operador | Pedidos en curso y pendientes (sin estado final). |
| `GET` | `/api/bff/orders/me` | Cliente | Pedidos filtrados del usuario autenticado. |
| `GET` | `/api/bff/orders/customer?email=` | Admin, Operador, Cliente | Pedidos filtrados por correo de cliente. |
| `POST` | `/api/bff/orders` | Admin, Operador, Cliente | Crear un pedido. |
| `PUT` | `/api/bff/orders/{id}/status` | Admin, Operador | Cambiar el estado de un pedido. |
| `GET` | `/api/bff/audit` | Admin | Timeline de auditoría (solo lectura). |
| `GET` | `/api/bff/reports/summary` | Admin | KPIs agregados en vivo. |
| `GET` | `/api/bff/reports/ventas-por-hora` | Admin | Serie de ventas agregadas por hora. |
| `GET` | `/api/bff/reports/lead-time-trend` | Admin | Lead time por pedido entregado. |
| `GET` | `/api/bff/reports/top-productos` | Admin | Ranking de productos más vendidos desde `OrderItemDTO`. |
| `*` | `/api/bff/kafka-admin/**` | Admin | Proxy hacia `ms-pedidos360-kafka_admin` para gestión de tópicos y grupos Kafka. |
| `*` | `/api/bff/rabbit-admin/**` | Admin | Proxy hacia `ms-pedidos360-rabbit_admin` para administrar colas, exchanges y bindings de RabbitMQ. |
| `POST` | `/api/bff/payments/create` | Usuario autenticado | Inicia un pago Webpay. |
| `GET` | `/api/bff/payments/commit` | Pública | Confirmación de pago y redirección al frontend. |

## Seguridad

- El frontend se autentica contra Azure AD vía MSAL y adjunta el JWT como `Authorization: Bearer <token>`.
- En despliegue cloud, AWS API Gateway (HTTP API) valida `issuer` y `audience` con un JWT Authorizer antes de enrutar, incluidas las rutas `/api/admin/*` y `/api/bff/kafka-admin/*`.
- Cada microservicio valida el token de forma independiente (`spring.security.oauth2.resourceserver.jwt.issuer-uri`) y aplica autorización por rol con `@PreAuthorize("hasAnyRole(...)")` y reglas en `SecurityConfig`. La administración de RabbitMQ y Kafka queda limitada a `Admin` / `Administrador`.
- El claim `roles` del JWT se mapea a authorities con prefijo `ROLE_`. Los roles usados en todo el sistema son: `Admin` / `Administrador`, `Operador` / `Operador de Logística`, `Cliente`.

## Pruebas

Las pruebas obligatorias de la pauta (RabbitMQ, seguridad, reglas de negocio y Apache Kafka) están automatizadas con JUnit 5 + Mockito + Spring Security Test.

### Cobertura de la pauta

| # | Prueba de la pauta | Resultado esperado | Módulo | Prueba automatizada |
|---|---|---|---|---|
| 01 | Sin token | La solicitud protegida es rechazada. | `orders` | `SecurityTest#cuandoSinToken_entoncesRechazado` |
| 02 | Token inválido o expirado | La solicitud es rechazada. | `orders` | `SecurityTest#cuandoTokenInvalidoOExpirado_entoncesRechazado` |
| 03 | Token válido con rol autorizado | La solicitud es procesada correctamente. | `orders` | `SecurityTest#cuandoAdministradorAutenticado_entoncesProcesado` |
| 04 | Token válido sin permiso suficiente | La solicitud es rechazada por autorización. | `orders` | `SecurityTest#cuandoClienteIntentaAccesoAdmin_entoncesRechazadoPorPermisos` |
| 05 | Regla de negocio inválida | La operación no se ejecuta y no se publica ningún mensaje. | `orders` | `OrderServiceTest#cuandoTransicionEstadoInvalida_entoncesLanzaIllegalStateException` |
| 06 | Regla de negocio válida | La operación se completa, se publica el mensaje y se devuelve el JSON esperado. | `orders` | `OrderServiceTest#cuandoCrearOrdenValida_entoncesProcesaYGuarda` |
| 08 | Publicación y consumo normal (las tres colas) | El mensaje es consumido y confirmado con ACK. | `notify` | `NotifyResilienceTest#cuandoConsumoEmailExitoso_entoncesConfirmaConAck`, `...KitchenExitoso...`, `...InvoiceExitoso...` |
| 09 | Mensaje con error no recuperable (las tres colas) | NACK sin requeue; el mensaje llega a la DLQ. | `notify` | `NotifyResilienceTest#cuandoErrorProcesamientoEmail_entoncesEnviaNackSinRequeueADlq`, `...Kitchen...`, `...Invoice...` |
| 10 | Error recuperable | Reintentos acotados y, si persiste, el mensaje termina en la DLQ. | `notify` | Suite completa `NotifyResilienceTest` |
| 11 | Administrador RabbitMQ: crear recurso válido | El recurso se declara correctamente en el broker. | `rabbit_admin` | `RabbitAdminTest#cuandoCrearColaValida_entoncesCreaRecursoExitosamente` |
| 12 | Administrador RabbitMQ: eliminar recurso | El recurso se elimina con éxito. | `rabbit_admin` | `RabbitAdminTest#cuandoEliminarColaExistente_entoncesBorraRecurso` |
| 13 | Administrador RabbitMQ: nombre vacío o configuración inválida | Se rechaza con HTTP 400 y no se crea nada. | `rabbit_admin` | `RabbitAdminTest#cuandoNombreColaVacio_entoncesLanzaExcepcionBadRequest` |
| 14 | Kafka Productor: emisión en creación de pedido | Publica `OrderEventDTO` en `orders.events` y `audit.timeline`. | `orders` | `OrderKafkaProducerTest#cuandoCrearPedido_entoncesPublicaDtoEnAmbosTopicosKafka` |
| 15 | Kafka Productor: emisión en actualización de estado | Emite evento actualizado hacia Kafka al cambiar el estado del pedido. | `orders` | `OrderKafkaProducerTest#cuandoActualizarEstadoAEntregado_entoncesEmiteEventoConNuevoEstado` |
| 16 | Kafka Consumidor Auditoría: persistencia válida | Consume desde `audit.timeline` y guarda registro inmutable en Oracle. | `audit` | `AuditEventListenerTest#cuandoEventoAuditoriaValido_entoncesPersisteEnBaseDeDatos` |
| 17 | Kafka Consumidor Auditoría: payload inválido a DLT | Rechaza mensaje corrupto para activar reintentos y enrutamiento a DLT. | `audit` | `AuditEventListenerTest#cuandoEventoAuditoriaInvalido_entoncesLanzaExcepcionParaReintentoYDlt` |
| 18 | Kafka Consumidor Reportería: KPIs y Top Productos | Calcula ventas, pedidos activos, lead time y top productos en tiempo real. | `report` | `ReportEventListenerTest#cuandoFlujoPedidoCompletado_entoncesActualizaMetricasYTopProductos` |
| 19 | Kafka Consumidor Reportería: payload inválido a DLT | Rechaza mensaje inválido para activar reintentos y enrutamiento a DLT. | `report` | `ReportEventListenerTest#cuandoEventoReporteInvalido_entoncesLanzaExcepcionParaReintentoYDlt` |
| 20 | Kafka Admin: solicitud sin token | Retorna HTTP 401 Unauthorized. | `kafka_admin` | `KafkaAdminSecurityTest#cuandoSinToken_entoncesRetornaUnauthorized` |
| 21 | Kafka Admin: solicitud con rol Cliente | Retorna HTTP 403 Forbidden. | `kafka_admin` | `KafkaAdminSecurityTest#cuandoRolCliente_entoncesRetornaForbidden` |
| 22 | Kafka Admin: solicitud con rol Admin | Retorna HTTP 200 OK y permite gestionar tópicos. | `kafka_admin` | `KafkaAdminSecurityTest#cuandoRolAdmin_entoncesPermiteListarTopicos` |

### Pruebas verificadas manualmente

| # | Prueba | Cómo verificarla |
|---|---|---|
| 07 | Estado de los clústeres | `rabbitmqctl cluster_status` / Management UI (15672) y Kafka-UI (8090): 3 brokers online con 0 particiones sub-replicadas. |
| 14b | Política de retención y particionado | Verificar 3 particiones, factor de replicación 3 y `retention.ms` en Kafka-UI (`http://localhost:8090`). |

### Ejecución

Desde la raíz de cada módulo:

```bash
./mvnw test
```

o una prueba puntual:

```bash
./mvnw test -Dtest="OrderKafkaProducerTest"
```

### Integración continua

El workflow de GitHub Actions `Pedidos360 - Pruebas solicitadas en la pauta` (`.github/workflows/ci.yml`) ejecuta las pruebas automatizadas de la tabla anterior como jobs independientes de la matriz, dejando cada fila de la pauta como un check separado con su resultado esperado registrado en el resumen de la ejecución. Se dispara en cada `push` y `pull_request` hacia `main`, `master` y `develop`, y manualmente con `workflow_dispatch`. Si una prueba falla, se suben los reportes de Surefire como artefacto.

## Requisitos

- Docker y Docker Compose.
- Para ejecutar un servicio fuera de Docker: JDK 21 y Maven Wrapper.
- App Registration en Azure AD con los scopes/roles configurados (`Admin`, `Operador`, `Cliente`).
- Credenciales de prueba de Transbank (ambiente de integración, ya embebidas en `WebpayController` para sandbox).

## Configuración

Variables relevantes por servicio (`application.yml`):

```yaml
spring:
  datasource:
    url: jdbc:oracle:thin:@oracle-pedidos360:1521/XEPDB1
  jpa:
    hibernate:
      ddl-auto: update   # genera el esquema si la tabla no existe aún
  kafka:
    bootstrap-servers: ${SPRING_KAFKA_BOOTSTRAP_SERVERS:kafka-1:29092,kafka-2:29093,kafka-3:29094}
  rabbitmq:
    host: ${SPRING_RABBITMQ_HOST:rabbit1-pedidos360}
  security:
    oauth2:
      resourceserver:
        jwt:
          issuer-uri: https://login.microsoftonline.com/<TENANT_ID>/v2.0
          audiences: <API_CLIENT_ID>
```

## Variables de entorno para AWS

Copiar `infra/apps/.env.example` a `infra/apps/.env` y completar:

| Variable | Uso |
|---|---|
| `PUBLIC_API_BASE_URL` | URL pública del API Gateway + `/api/bff`; Transbank retorna a `…/payments/commit`. |
| `FRONTEND_BASE_URL` | URL del frontend; orders y BFF redirigen a `/payment-result` tras el pago. |
| `INTERNAL_API_KEY` | Clave compartida orders ↔ catalog. El retorno de Webpay es público (sin JWT), así que el descuento de stock se autentica con el header `X-Internal-Key`. |
| `SPRING_RABBITMQ_ADDRESSES` | Nodos del clúster RabbitMQ. |

Sin `.env` se usan los valores locales por defecto.

## Ejecución con Docker Compose

```bash
git clone https://github.com/meninaaa/pedidos360-backend.git
cd pedidos360-backend/infra/apps

# Construir y levantar la infraestructura completa
# (Oracle XE, RabbitMQ x2, Kafka 3x3, Kafka-UI y los 8 microservicios)
docker compose up -d --build
```

Swagger de cada servicio disponible en `http://localhost:<puerto>/swagger-ui.html`.

URLs útiles:

- BFF: `http://localhost:8080`
- Administrador de RabbitMQ: `http://localhost:8086`
- Administrador de Kafka: `http://localhost:8087/swagger-ui.html`
- Kafka-UI: `http://localhost:8090`
- RabbitMQ Management (nodo 1): `http://localhost:15672` (guest / guest)
- RabbitMQ Management (nodo 2): `http://localhost:15673` (guest / guest)

## Despliegue en AWS

- **EC2** (recomendado `t3.medium` o superior, con **Elastic IP** asociada para evitar que la integración del API Gateway se rompa en cada reinicio) corriendo el stack completo, incluidos los clústeres Kafka y RabbitMQ, vía Docker Compose.
- **AWS API Gateway (HTTP API)** con:
  - Ruta proxy `ANY /{proxy+}` hacia la EC2, protegida por un **JWT Authorizer** (`issuer` y `audience` de Azure AD). Esto incluye `/api/admin/*` y `/api/bff/kafka-admin/*`.
  - Rutas específicas `GET /api/bff/payments/commit` y `POST /api/payments/commit`, **sin Authorizer**, para el retorno de Transbank.
  - **CORS** configurado nativamente en la API (no como ruta `OPTIONS` manual), ya que el preflight del navegador nunca lleva JWT y el Authorizer lo rechazaría.

## Estructura del repositorio

```
.
├── .github/
│   └── workflows/
│       └── ci.yml            # pruebas de la pauta (matriz)
├── infra/
│   ├── apps/
│   │   └── compose.yml       # stack completo unificado
│   ├── kafka/
│   │   └── compose.yml
│   └── mq/
├── ms-pedidos360-bff/
├── ms-pedidos360-orders/
├── ms-pedidos360-catalog/
├── ms-pedidos360-notify/
├── ms-pedidos360-audit/
├── ms-pedidos360-report/
├── ms-pedidos360-rabbit_admin/
└── ms-pedidos360-kafka_admin/
```

## Observaciones del estado actual

- La identificación del "dueño" de un pedido para el endpoint `/orders/customer` se hace comparando el claim `name`/email del JWT contra el campo `customerId` (texto libre), no contra un `userId` estable de Azure AD. Es suficiente para el alcance del caso, pero no es robusto ante usuarios con el mismo nombre.
- Las pruebas 07 (estado de los clústeres) y 14b (política de retención y particionado) no están automatizadas porque dependen de infraestructura en ejecución; se verifican manualmente en el Management UI y en Kafka-UI.
