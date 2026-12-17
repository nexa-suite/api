# Staging y capacidad de Nexa

## Staging local reproducible

Usa JDK 25 y Docker local. Ejecuta estos comandos desde `api/`.

```sh
NEXA_FIXTURE_DIR=$(mktemp -d)
python3 scripts/disposable-http-fixture.py start --staging --state-directory "$NEXA_FIXTURE_DIR"
python3 scripts/disposable-http-fixture.py status --state-directory "$NEXA_FIXTURE_DIR"
```

El modo prepara identidades sintéticas para Platform, Buyer, Warehouse, Dispatch,
Driver y la consola. Antes de publicar el archivo de conexión verifica tres
clusters PostgreSQL distintos, uno central y dos comerciales. Crea una marca
por API en cada tenant con el mismo slug y comprueba ambas bases y la central.
Cada marca debe existir una sola vez en la base de su tenant. La prueba conserva
el segundo tenant sin clientes comerciales y no agrega productos al catálogo.
Las comprobaciones del fixture también cubren credenciales de base distintas,
lecturas con el alcance correcto y almacenamiento privado compatible con S3.
Antes de habilitar las pruebas se comprueban también los avisos de solicitud
enviada y pedido confirmado en la bandeja de Sales y Company Owner. El Tenant
Admin técnico debe quedar fuera de ambos avisos. Si falla una comprobación,
el entorno no publica el archivo de conexión.

Ejecuta las demás pruebas Maven antes de arrancar staging o después de cerrarlo.
Una recompilación simultánea puede reemplazar clases de prueba que la API
todavía necesita cargar desde `target/test-classes`.

La API escucha en loopback. Ambos clientes web aceptan el archivo privado
`fixture.properties` mediante `NEXA_WEB_DISPOSABLE_FIXTURE` para sus pruebas
conectadas. La consola usa el mismo fixture y su [arranque de prueba con mTLS](../../web-clients/apps/console/README.md).
El correo queda en el capturador local. Usa los recorridos de aceptación de las
siguientes secciones para probar un cambio antes de publicarlo.

```sh
python3 scripts/disposable-http-fixture.py stop --state-directory "$NEXA_FIXTURE_DIR"
```

El runner retira los archivos de conexión y de operadores y detiene sus
contenedores. La duración predeterminada es de 30 minutos. Las bases y los
recursos sintéticos se recrean con cada ejecución. El aprovisionamiento
duradero del entorno Modern conserva su [guía local](tenant-business-database-local.md).

## Recorrido de aceptación

La empresa pasa de registro y aprobación a Tenant y Workspace `READY`.
El administrador crea un rol personalizado, el dueño asigna el rol permitido
y se verifican sus permisos efectivos en Platform y Operations Mobile.
El equipo registra un cliente, configura catálogo, precios, stock y crédito.
El comprador envía una solicitud, Ventas confirma el pedido, Almacén prepara,
Despacho lo entrega al conductor y el comprador confirma la recepción o
registra una discrepancia. Finanzas reconcilia el pago y el comprador puede
ver el documento y la notificación. El cierre operativo incluye revisión
de auditoría, exportación y restauración de una empresa.

La suite desechable de entregas del cliente web verifica un mismo pedido a
crédito desde Buyer Portal, Sales, Warehouse y Dispatch hasta la entrega y
recepción con los clientes Flutter. La prueba comprueba que otro tenant no
puede leer ese pedido, que el comprobante de entrega queda sellado y que el
comprador descarga el recibo PDF del pago conciliado con el checksum
registrado. Un pedido separado comprueba la continuación de una entrega
parcial y los reintentos después de perder la respuesta. Los clientes
Flutter de estos recorridos se ejecutan en el host con ubicación sintética.

Las pruebas de PostgreSQL verifican que pedidos concurrentes no exceden el
stock vendible ni el límite de crédito y que una base de tenant se puede
restaurar con credenciales nuevas conservando su aislamiento.

Quedan por comprobar los proveedores y la restauración del futuro entorno de
staging desplegado, además de GPS, cámara y conectividad intermitente en dispositivos
físicos. El registro de una empresa desde web requiere una publicación de
términos configurada para ese entorno.

En local, Buyer Portal reporta la transferencia de una cuenta por cobrar.
Platform permite revisarla en **Finance & documents → Bank transfers** con
`payment.reconcile`. La aprobación o conciliación crea la aplicación del
pago y solicita el recibo al worker de documentos. El escenario integrado
`MobileV1CoreContractsIT#buyerQrAcceptanceCompletesTheOrderOnceAndBuyerCanDownloadTheReconciledPaymentReceipt`
pasó sobre PostgreSQL desechable con el mismo pedido. Comprueba el rechazo
inicial, el reintento sin duplicación y la descarga Buyer del PDF.

## Topología propuesta para staging desplegado

| Componente | Demo con datos sintéticos | Piloto empresarial |
| --- | --- | --- |
| Platform y Buyer Portal | Dos compilaciones Angular estáticas en Cloudflare Pages, con hosts de un mismo sitio que la API o proxy de mismo origen. | Mismo empaquetado, HTTPS, dominio propio y pruebas de sesión en los orígenes definitivos. |
| API compartida | Render Free para un recorrido acotado, sujeto a arranque en frío y memoria disponible. | Instancia activa con CPU y memoria elegidas por medición. Escalar réplicas después de medir conexiones, CPU y esperas. |
| Datos | Neon Free, con proyectos de prueba separados para la base central y cada base comercial. | PostgreSQL administrado, credenciales por base y presupuesto agregado de conexiones. Separar datos y credenciales de cada entorno. |
| Archivos y providers | Archivo sintético en storage privado compatible con S3. Sandbox de pago y correo controlado cuando estén conectados. | Recursos y permisos por tenant, análisis de archivos, pagos reconciliables y restore de documentos. R2 es un candidato que requiere comprobar la compatibilidad del adaptador. |

Render Free baja la API tras 15 minutos de inactividad, y su PostgreSQL
gratuito expira a los 30 días. Para un piloto se debe medir con la API activa,
PostgreSQL de la misma región y límites de recursos similares al candidato.
[Render Free](https://render.com/docs/free) ·
[Cloudflare Pages](https://developers.cloudflare.com/pages/platform/limits/) ·
[Neon](https://neon.com/pricing) · [Cloudflare R2](https://developers.cloudflare.com/r2/pricing/)

El `render.yaml` existente pertenece al entorno académico anterior. La
[composición cloud](tenant-business-database-cloud.md) actual cubre
lecturas acotadas e inbox HTTP. Para habilitar la operación comercial en
staging se requiere un aprovisionador cloud que cree y verifique la base, sus
credenciales y recursos, una migración separada del arranque de réplicas y
evidencia por comando, worker y callback habilitado.

Antes de incorporar un cliente, ensayar restauración del tenant y sus archivos,
rotación de credenciales, fallo de un proveedor, aislamiento bajo carga y vuelta
a una revisión compatible. Medir latencia HTTP, conexiones activas y en espera,
CPU, memoria, tiempo de consultas y antigüedad de la cola. Desplegar el mismo
artefacto probado en staging.

## Primera medición local de lectura

Desde `api/`, iniciar el fixture HTTP desechable. Usar el directorio privado
que indica el comando como valor de `NEXA_FIXTURE_DIR` y detener el fixture
al terminar. Para repetir niveles concretos se puede definir
`NEXA_LOCAL_CAPACITY_LEVELS=75,100`. El arranque acepta
`--central-pool-size` para comparar el presupuesto de conexiones del fixture.

```sh
python3 scripts/disposable-http-fixture.py start --seconds 1200
node ops/load/local-read-capacity.mjs "$NEXA_FIXTURE_DIR" staggered
node ops/load/local-read-capacity.mjs "$NEXA_FIXTURE_DIR" burst
python3 scripts/disposable-http-fixture.py stop --state-directory "$NEXA_FIXTURE_DIR"
```

El script usa tres sesiones sintéticas en dos tenants, seis lecturas por
API y 20, 50 y 100 clientes virtuales durante 20 segundos por nivel. Cada
cliente intenta una lectura cada 750 ms. La distribución escalonada reparte
los inicios. La ráfaga los alinea. El reporte incluye solicitudes por segundo,
estados, percentiles y desglose por ruta. Se valida un marcador de catálogo
distinto por tenant. Los tiempos incluyen transporte local, respuesta y
lectura del cuerpo. Los percentiles informados corresponden a respuestas
correctas.

| Clientes virtuales | Lectura repartida p95 | Lectura en ráfaga p95 | Errores inesperados en ambos ensayos |
| ---: | ---: | ---: | ---: |
| 20 | 27 ms | 253 ms | 0 |
| 50 | 31 ms | 482 ms | 0 |
| 100 | 883 ms | 992 ms | 0 |

En el nivel de 100 clientes se completaron 2 609 lecturas repartidas
(125,8/s) y 2 573 en ráfaga (124/s). El fixture usa cuatro conexiones de
runtime central y dos por pool comercial. Los resultados describen este
fixture local, con tres sesiones reutilizadas. El máximo de capacidad y
el rendimiento de escrituras, login concurrente, dispositivos y cloud se
deben medir con sus cargas propias.

En una repetición instrumentada, 75 clientes repartidos dieron 60 ms p95
y 100 dieron 922 ms p95. Una muestra de hilos a 100 mostró 75 hilos HTTP
esperando una conexión Hikari. Las pilas estaban en resolución central de
sesión, membresía, permisos o binding. La muestra de 75 clientes no mostró
esas esperas. La comparación se limita al presupuesto del fixture.

El candidato local consolida membresía, Tenant, Workspace y roles base en una
consulta. También lee permisos efectivos y su versión en una sola consulta.
Los controles de sesión y la comprobación de autoridad del router se ejecutan
en los mismos puntos. La repetición local mantuvo cuatro conexiones
centrales y el mismo patrón de carga.

| Clientes virtuales | Lectura repartida p95 | Lectura en ráfaga p95 |
| ---: | ---: | ---: |
| 75 | 31 ms | 413 ms |
| 100 | 29 ms | 521 ms |

A 100 clientes se completaron 2 668 lecturas repartidas (128,6/s) y 2 700
en ráfaga (133,1/s), todas válidas. El p95 repartido quedó por debajo del
objetivo inicial de 350 ms. La ráfaga todavía supera el objetivo y siguen
pendientes escrituras, medición sostenida y pruebas en dispositivos.

Con ocho conexiones centrales, los tres niveles repartidos devolvieron
únicamente respuestas HTTP 200 válidas.

| Clientes virtuales | Solicitudes/s | p50 | p95 | p99 |
| ---: | ---: | ---: | ---: | ---: |
| 100 | 127,9 | 73 ms | 724 ms | 874 ms |
| 125 | 153,3 | 633 ms | 983 ms | 1 141 ms |
| 150 | 157,5 | 874 ms | 1 256 ms | 1 433 ms |

El incremento de conexiones redujo la mediana a 100 clientes. El percentil
95 sigue por encima del objetivo y el rendimiento apenas crece de 125 a 150.
El siguiente diagnóstico debe medir las consultas centrales por solicitud
y repetir la carga con escritura y datos representativos.

### Repetición local del 2 de diciembre de 2026

El mismo script se ejecutó con 100 clientes virtuales, tres sesiones en dos
tenants y el pool central de cuatro conexiones. Cada ensayo duró 20 segundos.
Los tres devolvieron solo HTTP 200 con las comprobaciones del script satisfechas.

| Patrón | Lecturas | Lecturas/s | p50 | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Escalonado | 2 212 | 106,6 | 647 ms | 1 768 ms | 2 823 ms |
| Ráfaga | 2 685 | 129,4 | 357 ms | 793 ms | 1 125 ms |
| Escalonado, repetición | 2 338 | 112,7 | 407 ms | 1 424 ms | 1 776 ms |

El host compartía recursos con pruebas locales. El p95 superó 350 ms en
los tres ensayos. Para atribuir la variación hace falta repetir con carga
aislada e instrumentar las esperas del API y de PostgreSQL.

En otra ejecución sin compilaciones web ni suites conectadas simultáneas,
el fixture con cuatro conexiones centrales devolvió solo HTTP 200.

| Patrón | Lecturas | Lecturas/s | p50 | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Escalonado | 2 669 | 128,6 | 20 ms | 75 ms | 199 ms |
| Ráfaga | 2 700 | 133,1 | 402 ms | 524 ms | 573 ms |

Tres muestras de hilos durante el ensayo escalonado encontraron 0, 12 y
0 hilos HTTP esperando en Hikari. En la segunda muestra, diez estaban en el
filtro de contexto de acceso y dos en la revalidación del enrutador del
tenant. La presión fue intermitente y la ráfaga todavía supera el objetivo.

Con Chromium local y los builds de producción, una sesión fría por web midió
131 ms hasta el formulario en Platform y 68 ms en Buyer Portal. Desde el
envío del formulario hasta el contenido autenticado se observaron 317 ms
y 1 302 ms, respectivamente. Son muestras individuales en loopback con la
API activa, útiles como referencia para repetir en staging con red y
dispositivo representativos.

Objetivo inicial propuesto para staging con 100 sesiones activas y mezcla de
operaciones realista. Lecturas p95 ≤ 350 ms, escrituras ordinarias p95 ≤ 800 ms,
menos de 0,5 % de errores inesperados y cero fugas, duplicados o pérdida de
operaciones confirmadas. Medir por separado carga de pantalla/interacción
en navegador y Flutter, ráfaga de login, comandos concurrentes, arranque en
frío y estabilidad sostenida. Correlacionar el percentil de cola con consultas,
conexiones y CPU antes de cambiar tamaños de pools o réplicas.

### Repetición local del 5 de diciembre de 2026

Se ejecutaron tres ensayos de 20 segundos con 100 clientes virtuales, tres
sesiones reutilizadas en dos tenants y cuatro conexiones centrales. El
fixture incluyó datos sintéticos de despacho y aprovisionamiento.

| Patrón | Lecturas | Lecturas/s | p50 | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Escalonado | 1 867 | 89,9 | 598 ms | 2 084 ms | 2 430 ms |
| Ráfaga | 2 398 | 115,6 | 115 ms | 1 335 ms | 3 259 ms |
| Escalonado, repetición | 2 669 | 128,6 | 22 ms | 43 ms | 85 ms |

Todas las lecturas devolvieron HTTP 200 y pasaron las comprobaciones del
script. Durante el último ensayo, una captura de hilos HTTP no mostró esperas
por conexiones Hikari. La causa de la variación entre ensayos sigue sin
determinarse. El objetivo de 350 ms p95 solo se cumplió en la última
repetición. Se necesita una prueba aislada y sostenida con lecturas,
escrituras y sesiones independientes para decidir cambios de infraestructura.

## Carga mixta con 100 sesiones independientes

Desde `api/`, iniciar un nuevo fixture con perfiles sintéticos de Sales,
BOM y Warehouse. Ejecutar cada medición sin otras pruebas en paralelo.

```sh
NEXA_FIXTURE_DIR=$(mktemp -d)
python3 scripts/disposable-http-fixture.py start --staging --capacity-actors --seconds 900 --state-directory "$NEXA_FIXTURE_DIR"
node ops/load/local-mixed-capacity.mjs "$NEXA_FIXTURE_DIR" 100 30 --burst
node ops/load/local-mixed-capacity.mjs "$NEXA_FIXTURE_DIR" 100 120
node ops/load/local-mixed-capacity.mjs "$NEXA_FIXTURE_DIR" 100 30 --burst
python3 scripts/disposable-http-fixture.py stop --state-directory "$NEXA_FIXTURE_DIR"
```

Cada sesión programa una petición cada 750 ms. Por defecto, el cliente reparte
las peticiones a lo largo de ese intervalo. Con `--burst` todas las sesiones
inician el ciclo juntas. `peakInFlight` mide el máximo de peticiones pendientes
en el generador, incluidas las que esperan transporte. `missedActions` cuenta
los turnos perdidos si una sesión no puede mantener el ritmo. Las mediciones
excluyen el acceso por grupos de cinco personas, la preparación de clientes y
los ocho segundos de calentamiento de cada ejecución. La segunda ráfaga usa
el mismo proceso de la API con nuevas sesiones y nuevos clientes comerciales.

El ensayo del 7 de diciembre de 2026 autenticó 100 identidades distintas con
50 por tenant. Preparó una cuenta comercial privada para cada Sales y validó
su asignación antes de medir. Durante 120 segundos, cada sesión programó una
petición cada 750 ms. La mezcla incluyó lecturas de catálogo, pedidos,
clientes y notificaciones, y cambios versionados de clientes y perfiles.
El fixture utilizó ocho conexiones centrales y un pool comercial por tenant.

| Operación | Solicitudes correctas | p50 | p95 | p99 |
| --- | ---: | ---: | ---: | ---: |
| Lectura | 14 000 | 15 ms | 25 ms | 34 ms |
| Escritura | 2 001 | 13 ms | 22 ms | 31 ms |

Se observaron 133,3 solicitudes por segundo. Las 16 001 respuestas fueron
HTTP 200 y cumplieron las comprobaciones de contenido, alcance y versiones.
No se omitieron acciones programadas. Las 8 000 lecturas de catálogo
verificaron un marcador propio del tenant. Los tiempos incluyen transporte y
lectura de la respuesta en loopback después de autenticar y calentar el sistema.
La prueba cubre escrituras ordinarias sobre recursos distintos. La contención
de stock y crédito se valida con las pruebas de concurrencia de la API.
Faltan el ensayo con datos representativos en staging y la ráfaga de inicio
de sesión.

### Repetición local del 12 de diciembre de 2026 con V202

Se ejecutó la secuencia anterior con ocho conexiones centrales, 50 cuentas
por tenant y bases físicas separadas. Participaron 60 cuentas Sales, 20 BOM y
20 Warehouse. La columna de pico mide solicitudes pendientes en el cliente.

| Patrón | Duración | Pico | Lecturas | p95 lectura | Escrituras | p95 escritura |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Primera ráfaga | 30 s | 100 | 3 500 | 376 ms | 500 | 351 ms |
| Repartido | 120 s | 12 | 14 000 | 24 ms | 2 000 | 21 ms |
| Segunda ráfaga | 30 s | 100 | 3 500 | 299 ms | 500 | 283 ms |

Las 24 000 respuestas pasaron los controles de contenido y estado HTTP.
Cada ensayo registró 133,3 solicitudes/s y cero turnos omitidos. La primera
ráfaga superó el objetivo de lectura por 26 ms. La segunda cumplió con el
mismo proceso. Dos muestras no bastan para atribuir la diferencia a la JVM.

El script devuelve código 1 si falla un control de `checks`, incluso con
todas las respuestas válidas. Exige alcanzar el pico solicitado en modo
ráfaga, cumplir el ritmo y los dos umbrales p95 y validar cada respuesta.
Los resultados excluyen el inicio de sesión simultáneo, la red pública y
la competencia por el mismo lote o saldo.

### Candidato 1.0.0-rc.1 en local, 12 de diciembre de 2026

Se repitió la misma secuencia en dos bases comerciales nuevas con el
manifiesto de 48 migraciones hasta V50. Las 100 sesiones completaron
24 000 operaciones válidas a 133,3 solicitudes/s, sin turnos omitidos.

| Patrón | Duración | Pico | Lecturas | p95 lectura | Escrituras | p95 escritura |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Primera ráfaga | 30 s | 100 | 3 500 | 320 ms | 500 | 298 ms |
| Repartido | 120 s | 11 | 14 000 | 22 ms | 2 000 | 19 ms |
| Segunda ráfaga | 30 s | 100 | 3 500 | 307 ms | 500 | 285 ms |

Las tres ventanas cumplieron los umbrales locales de 350 ms para lectura
y 800 ms para escritura. Las sesiones ya estaban autenticadas. El pico
representa peticiones en vuelo desde el generador. La variación de las
ráfagas entre ejecuciones requiere repetir la medición en el entorno de destino.
