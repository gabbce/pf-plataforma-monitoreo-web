# Entorno Docker central del Prototipo 1

El proyecto Compose `pfc-platform` construye Gestión, Registros y Gateway con
Maven Wrapper y Temurin 25 LTS. El frontend se construye con Node.js 26.13.1 y
npm 12.2.3 a partir de su lockfile y se sirve con NGINX 1.30.7. Las imágenes
base y de bases de datos se fijan por versión y digest.

| Servicio | Dirección interna | Volúmenes |
|---|---|---|
| Gestión | `management:8081` | |
| Registros | `records:8082` | |
| Gateway | `gateway:8080` | |
| NGINX con el frontend | `nginx:80` | |
| PostgreSQL 19.0 de Gestión | `postgres:5432` | `postgres_data` |
| Provisión de PostgreSQL para Gestión | Proceso de ejecución única | |
| MongoDB 9.0.8 de Registros | `mongodb:27017` | `mongo_data` y `mongo_config` |
| Provisión de MongoDB para Registros | Proceso de ejecución única | |

Gestión y Registros esperan que su base esté disponible y que termine su
aprovisionamiento. NGINX es el único servicio con un puerto publicado. Escucha en el host
en `127.0.0.1:8095` y se conecta tanto a la red de entrada como a la privada.
El [auxiliar](../auxiliary/README.md) conserva su propia red y usa la publicación
de NGINX a través del host en Docker Desktop. El resto del central solo usa su
red interna. Solo Gestión y su proceso de provisión comparten con PostgreSQL
la red privada `management-db`. Solo Registros y su proceso de provisión
comparten con MongoDB la red privada `records-db`.

NGINX sirve el frontend y reenvía `/api` y `/integration` a Spring Cloud
Gateway. Gateway conserva el método, la ruta y los parámetros. Las rutas web
de ingreso, listado y detalle de máquinas llegan a Gestión. Registros recibe
DATA y eventos de ciclo en `POST /integration/v1/records`, recibe las señales
de actividad y atiende las consultas de últimas lecturas e histórico.
Gateway dirige a Gestión las rutas
`GET /integration/v1/configuration` y `POST /integration/v1/configuration-results`.
Las sondas Actuator de los servicios son internas.

## Arranque diario

Para preparar una demostración aislada que no reutilice los volúmenes ni
los secretos del entorno diario, seguir el [guion de P1](../../docs/guion-demostracion-p1.md).

Desde la raíz, en Linux o WSL, usa `make dev` para preparar la configuración,
construir y arrancar el entorno central y cargar la máquina ficticia y las
cuentas de prueba. Abre `http://localhost:8095/` y consulta las credenciales
con `make cuentas`.

El servicio `nginx` compila la ficha con la espera entre actualizaciones
definida por `VITE_SESSION_REFRESH_MS`. Consulta la
[guía del frontend](../../docs/guia-frontend.md#actualización-automática-de-la-ficha)
para cambiarla al reconstruir la imagen.

| Comando | Operación |
| --- | --- |
| `make estado` | Muestra el estado de los servicios. |
| `make logs` | Sigue los registros de todos los servicios. |
| `make logs SERVICIO=management` | Sigue los registros de Gestión. |
| `make parar` | Detiene el entorno y conserva los datos. |

El [archivo de cuentas de desarrollo](cuentas-desarrollo.env) define en texto
plano la contraseña ficticia `pfc-desarrollo` para las tres cuentas locales.
Make le pasa este archivo solo al proceso de carga de cuentas.
Para reutilizar contraseñas ya cargadas en un volumen propio, guarda los valores
correspondientes en un archivo local con las mismas variables y ejecuta
`make dev CUENTAS=/ruta/al/archivo.env`. La carga rechaza datos incompatibles y
conserva las cuentas existentes.

## Preparación manual

Usar Docker Engine y el plugin Compose en Linux o WSL, con acceso a los
registros de imágenes y dependencias durante la construcción. Ejecutar los
comandos desde la raíz del repositorio, ubicado en el sistema de archivos de
Linux o WSL para conservar los permisos. Los comandos de preparación requieren
OpenSSL. El resguardo cifrado requiere GnuPG.

```sh
./infrastructure/platform/prepare-local-config.sh
```

El script genera las contraseñas de inicialización de PostgreSQL y MongoDB,
las contraseñas de base de Gestión y Registros y el secreto de servicio para
que Registros consulte a Gestión si faltan. Conserva los archivos existentes.
Los secretos usan modo `0444` dentro
del directorio `0700` para que los procesos puedan leer sus archivos montados en
solo lectura después de bajar privilegios.

Abrir `http://localhost:8095/` desde el host Docker. Esta entrada HTTP
corresponde al entorno de desarrollo local. El despliegue de la demo y la
conexión de Stations externas requieren HTTPS.

## Gestión y PostgreSQL

El servicio `provision-management` usa la contraseña administrativa de
PostgreSQL para preparar el rol `management_app`, propietario del esquema
`management`, e instalar `btree_gist` en `public`. Verifica la conexión por
SCRAM, los propietarios y los privilegios. El contenedor de Gestión se conecta
con la contraseña de su propio rol y ejecuta las migraciones Flyway al arrancar.

Para un volumen previo al aprovisionamiento, volver a ejecutar
`prepare-local-config.sh` y arrancar el central con los archivos y el volumen
existentes. Si el rol ya existe, conservar la contraseña que se usó al crearlo.
La provisión detecta inconsistencias y se detiene. Para diagnosticar el proceso:

```sh
docker compose -f infrastructure/platform/compose.yaml logs provision-management
```

Para ejecutar el JAR fuera de Compose, configurar `SPRING_DATASOURCE_URL` con
la URL JDBC de la base `management` aprovisionada y accesible desde ese proceso,
`SPRING_DATASOURCE_USERNAME=management_app` y `SPRING_DATASOURCE_PASSWORD` con
el valor de su secreto. El Compose central mantiene PostgreSQL en su red privada.

El arranque habitual crea el esquema de tablas mediante Flyway. Cargar por
separado la máquina ficticia y el catálogo de demostración después de arrancar
el central:

```sh
docker compose -f infrastructure/platform/compose.yaml run --rm management load-demo-fixture
```

Para un JAR con las variables de conexión ya configuradas:

```sh
java -jar backend/management/target/management-0.0.1-SNAPSHOT.jar load-demo-fixture
```

El comando usa un proceso sin servidor HTTP. Carga el chasis textual `000123`
y asocia `engine.rpm` con `rpm-b` y `engine.coolant_temperature` con `coolant-a`
desde el 15/01/2026 a las 12:00 UTC. La transacción audita cada alta efectiva.
La repetición idéntica conserva filas y auditoría. Si encuentra una fila
incompatible, revierte la carga.

### Acceso web de demostración

Gestión guarda las cuentas y sus permisos en su PostgreSQL privado. Cargar
las cuentas después del catálogo, desde Bash. Ingresar contraseñas de
demostración propias cuando se soliciten y conservarlas fuera del
repositorio y de las imágenes.

| Identificador | Acceso a máquinas | Variable de contraseña |
|---|---|---|
| `tecnico-ejemplo` | Servicio Técnico con alcance global | `PFC_DEMO_TECHNICIAN_PASSWORD` |
| `propietario-ejemplo` | Propietario de `000123` desde el 15/01/2026 a las 12:00 UTC | `PFC_DEMO_OWNER_PASSWORD` |
| `propietario-sin-asociacion` | Propietario con listado vacío | `PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD` |

```bash
read -rs -p 'Contraseña de Servicio Técnico: ' PFC_DEMO_TECHNICIAN_PASSWORD
printf '\n'
read -rs -p 'Contraseña del Propietario asociado: ' PFC_DEMO_OWNER_PASSWORD
printf '\n'
read -rs -p 'Contraseña del Propietario sin asociación: ' PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD
printf '\n'
export PFC_DEMO_TECHNICIAN_PASSWORD PFC_DEMO_OWNER_PASSWORD PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD
docker compose -f infrastructure/platform/compose.yaml run --rm \
  -e PFC_DEMO_TECHNICIAN_PASSWORD -e PFC_DEMO_OWNER_PASSWORD \
  -e PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD management load-demo-web-accounts
unset PFC_DEMO_TECHNICIAN_PASSWORD PFC_DEMO_OWNER_PASSWORD PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD
```

Este procedimiento manual permite usar contraseñas elegidas al crear las
cuentas. Para el flujo diario, usa el [arranque diario](#arranque-diario).

Las contraseñas admiten hasta 72 bytes UTF-8 y deben contener algún carácter
distinto de espacio en blanco. El comando registra las altas efectivas y
verifica el estado y los hashes de las cuentas existentes. Una repetición con
las mismas contraseñas y datos conserva el contenido y la auditoría. Una
colisión revierte la carga. Para cargar desde un JAR con las variables de
conexión y contraseñas ya exportadas, ejecutar
`java -jar backend/management/target/management-0.0.1-SNAPSHOT.jar load-demo-web-accounts`.

### Sesión web

Usa `localhost` con un navegador compatible con cookies `Secure` en HTTP
local y HTTPS en la demo. Las tres cookies usan `Secure`, `HttpOnly` y
`SameSite=Lax`. El contexto previo `PFC_LOGIN` y la sesión `PFC_SESSION`
usan `Path=/api/v1`. La credencial persistente `PFC_REMEMBER` se limita
a `Path=/api/v1/auth`.

Gestión admite estos plazos en el entorno de su proceso.

| Variable | Valor predeterminado | Vigencia |
| --- | --- | --- |
| `PFC_WEB_CSRF_TTL` | 5 minutos | Contexto previo al ingreso o la restauración |
| `PFC_WEB_SESSION_TTL` | 4 horas | Inactividad |
| `PFC_WEB_ABSOLUTE_TTL` | 12 horas | Máximo desde la emisión de cada sesión |
| `PFC_WEB_REMEMBER_TTL` | 30 días | Máximo fijo desde el ingreso con Recordarme |

Las rutas siguientes son relativas a `/api/v1/auth`. Cada POST y DELETE
requiere el token CSRF del contexto correspondiente en `X-CSRF-TOKEN`.

- **Ingreso.** Obtén el contexto mediante `GET /csrf`. Envía `identifier`,
  `password` y opcionalmente `rememberMe` en `POST /session`. El ingreso
  devuelve `204` y una cookie de sesión sin persistencia. Solo con
  `rememberMe: true` se emite la credencial persistente.
- **Vigencia.** `GET /session` devuelve la hora del servidor, los límites
  de sesión, el vencimiento del acceso recordado y dos identificadores
  opacos. `identity` distingue el ingreso y `accountIdentity` permite
  reconocer la misma cuenta al volver a ingresar. Ninguno autoriza por sí
  mismo. La consulta y el sondeo de datos no renuevan la sesión.
- **Actividad.** Obtén el token de `GET /csrf?purpose=logout` y envía
  `POST /session/activity` sin cuerpo tras una interacción o cada cinco
  minutos en primer plano. La actividad actualiza la inactividad hasta
  el límite absoluto.
- **Restauración.** Ante una sesión ausente o vencida (`401`), obtén un
  contexto previo con `GET /csrf` y envía `POST /session/restore` sin
  cuerpo. Si el acceso recordado sigue vigente, Gestión emite otra sesión
  y rota la credencial sin extender su vencimiento. Conserva `identity`.
  Si otra pestaña ya restauró la sesión, devuelve su estado sin renovarla.
  Un `403` por revocación o denegación impide la restauración.
- **Cierre.** Obtén el token de `GET /csrf?purpose=logout` y envía
  `DELETE /session`. Basta la credencial recordada vigente si la sesión
  ya venció. Gestión revoca ambos accesos y responde `204` con ambas
  cookies expiradas.

La API resuelve el permiso y la asociación vigentes en cada consulta. El campo
`lastAuthenticatedContactAt` refleja el último contacto autenticado de la
máquina. Se devuelve `null` hasta que Gestión registra el primero.

Para ejecutar las pruebas de Gestión con Docker disponible, usar
`./mvnw -pl backend/management -am verify`. Las pruebas de integración usan
la imagen PostgreSQL fijada por digest y una base separada para el cambio de
vigencia a las 12:05 UTC. Flyway 12.11.0 advierte que PostgreSQL 19 supera su
última versión verificada, PostgreSQL 18.

## Identidad técnica de Station

Gestión conserva en su PostgreSQL el chasis textual, el productor, las operaciones
autorizadas y el verificador de la credencial. Carga primero el catálogo. La
provisión y la revocación se ejecutan por separado del arranque de la plataforma.
En el ejemplo, `station-01` identifica un productor ficticio del chasis `000123`
con permiso para enviar registros (`RECORDS_WRITE`).

Genera una credencial hexadecimal de 32 bytes una sola vez. En Bash, usa una
ruta nueva en un directorio restringido fuera del repositorio para guardarla
cifrada. GnuPG solicita la frase de paso.

```bash
(
  set -euo pipefail
  umask 077
  openssl rand -hex 32 |
    gpg --symmetric --cipher-algo AES256 --output /ruta/protegida/station-01-token.gpg
)
```

Pasa el secreto por la entrada estándar del proceso de provisión.
Para el recorrido completo del auxiliar, incluir los tres permisos desde
la primera alta. Si solo se necesita la ingesta, usar únicamente
`RECORDS_WRITE`. Una segunda alta no amplía los permisos.

```bash
(
  set -euo pipefail
  gpg --decrypt /ruta/protegida/station-01-token.gpg |
    docker compose -f infrastructure/platform/compose.yaml run --no-deps --rm -T \
      management provision-station 000123 station-01 RECORDS_WRITE CONFIGURATION_READ CONFIGURATION_RESULTS_WRITE
)
```

El alta devuelve `CREATED`. Repetirla con la misma credencial y operaciones
devuelve `ALREADY_EXISTS` mientras está vigente y `ALREADY_REVOKED` si fue
revocada. Un secreto o alcance incompatible, incluido un secreto vinculado a
otra identidad, detiene el comando con error y conserva los datos previos.

Para revocar la credencial, indica el chasis y el productor.

```sh
docker compose -f infrastructure/platform/compose.yaml run --no-deps --rm -T \
  management revoke-station 000123 station-01
```

El comando devuelve `REVOKED` en la primera ejecución y `ALREADY_REVOKED`
en las siguientes. Gestión audita el alta y la revocación efectivas. En este
paso se conserva una credencial por par Instancia/productor.

## Configuración inicial de Station

Ejecuta `load-demo-fixture` también sobre instalaciones anteriores al agregado
de los parámetros. La carga conserva el catálogo compatible y agrega cuatro
intervalos del Tipo `embolsadora` desde el 15/01/2026 a las 12:00 UTC.
Son referencias provisionales de P1, sin umbrales físicos. Cada parámetro
admite enteros positivos en segundos.

Para consultar, informar y enviar DATA, incluye las tres operaciones en el
alta inicial. En el ejemplo anterior, la línea del servicio queda así:

```sh
management provision-station 000123 station-01 RECORDS_WRITE CONFIGURATION_READ CONFIGURATION_RESULTS_WRITE
```

El comando de alta no modifica permisos existentes. Si el par ya tiene
solo `RECORDS_WRITE`, prepara otra identidad de prueba con su propio secreto
y usa su identificador de productor en ambas operaciones.

Usa la entrada de plataforma (HTTP local en el puerto 8095, HTTPS en el
despliegue) con `Authorization: Bearer <credencial de Station>`. Gestión
comprueba Instancia, productor y permiso de cada operación y registra el
contacto autenticado. La consulta no acredita la aplicación en Station.

### Consultar la versión efectiva

`GET /integration/v1/configuration?instanceId=000123&producerId=station-01`
requiere `CONFIGURATION_READ`. Gestión selecciona las asignaciones vigentes
según la hora del servidor, con inicio inclusivo y fin exclusivo. Para cada
clave prevalece la asignación de Instancia sobre la de Tipo. Sin todas las
claves definidas para el Tipo responde `404`. La misma Instancia, vigencia
y conjunto de valores conservan el identificador de versión. El ejemplo de
respuesta `200` usa un identificador ilustrativo.

```json
{
  "instanceId": "000123",
  "configVersion": "6978c019-36d4-424d-b4c7-aac6710bc674",
  "validFrom": "2026-01-15T12:00:00Z",
  "validUntil": null,
  "parameters": {
    "engine.rpm.readInterval": {"value": 1, "type": "INTEGER", "unit": "s", "minimum": 1},
    "engine.coolant_temperature.readInterval": {"value": 2, "type": "INTEGER", "unit": "s", "minimum": 1},
    "engine.rpm.recordInterval": {"value": 60, "type": "INTEGER", "unit": "s", "minimum": 1},
    "engine.coolant_temperature.recordInterval": {"value": 60, "type": "INTEGER", "unit": "s", "minimum": 1}
  }
}
```

### Informar el resultado

`POST /integration/v1/configuration-results` requiere
`CONFIGURATION_RESULTS_WRITE` y `Content-Type: application/json`. El cuerpo
admite hasta 4096 bytes. Usa la versión devuelta por Gestión y un
`resultId` estable por informe.

```json
{
  "instanceId": "000123",
  "producerId": "station-01",
  "resultId": "informe-001",
  "configVersion": "6978c019-36d4-424d-b4c7-aac6710bc674",
  "result": "APPLIED",
  "appliedConfigVersion": "6978c019-36d4-424d-b4c7-aac6710bc674",
  "reportedAt": "2026-01-15T12:00:00Z"
}
```

Con `APPLIED` las dos versiones coinciden. Con `REJECTED` se incluye
`reason` y se indica la versión anterior que sigue aplicada, o `null` si
no hay ninguna. Las versiones deben pertenecer a la Instancia.
`reportedAt` usa UTC terminado en `Z`, con precisión máxima de microsegundos.
Se omite o vale `null` si falta una referencia válida. Gestión conserva
por separado la primera recepción.

La respuesta `204` confirma la persistencia del informe o una repetición
idéntica. Si se pierde la respuesta, reenvía el mismo contenido. Una versión
desconocida o la reutilización de `(instanceId, resultId)` con otro contenido
produce `409`. Un fallo de persistencia devuelve `503` sin confirmación.

Ambas operaciones devuelven `401` ante un Bearer ausente o mal formado,
`403` ante una credencial no autorizada y `400` ante datos inválidos.
El informe devuelve `413` por exceso de tamaño y `415` para otros tipos
de contenido.

## Consulta interna de autorización desde Registros

Registros consulta a Gestión en `POST /internal/v1/station-authorizations/check`
por la red privada del entorno central. NGINX y Gateway excluyen esa ruta.
El cliente toma la URL de `PFC_INTERNAL_MANAGEMENT_URL`, configurada como
`http://management:8081` en Compose local. Registros y Gestión reciben el
archivo `records-to-management-token` bajo `pfc.internal.records-token`.
Registros usa ese secreto como credencial `Authorization: Bearer` de servicio.

El cuerpo JSON lleva `instanceId`, `producerId`, `operation` y `stationToken`.
El cliente solicita `RECORDS_WRITE`. Gestión autentica al servicio antes de
leer el cuerpo de hasta 4 KiB y comprueba la credencial de Station y su alcance
en cada pedido.

| Respuesta | Significado |
| --- | --- |
| `204` | Registros puede usar la credencial para la operación solicitada. |
| `401` | Falta la autenticación de Registros o su credencial es inválida. |
| `403` | La identidad técnica de Station o la operación quedan fuera del alcance autorizado. |
| `400` | La solicitud autenticada tiene un formato inválido. |
| `503` | Gestión no pudo consultar la autorización. |

El cliente distingue una denegación de Station de un problema de comunicación o
configuración. Para la recepción DATA usa la operación privada
`POST /internal/v1/station-authorizations/check-and-record-contact`, con el
mismo cuerpo y tratamiento de estados. Gestión devuelve `204` cuando autoriza
al productor y confirma el contacto con hora UTC del servidor. Una denegación
deja ese instante intacto. Registros tampoco procesa el lote si Gestión falla
al confirmar ese contacto. El máximo por máquina se devuelve en el listado y
el detalle web.

## Consulta interna de contexto DATA

Registros consulta `POST /internal/v1/data-context/resolve` en Gestión con la
misma URL y credencial de servicio. La ruta queda fuera de NGINX y Gateway.
La consulta usa la definición DATA del Tipo asociado al chasis textual.

```json
{
  "instanceId": "000123",
  "definitionId": "engine.rpm",
  "timeValidity": "VALID",
  "occurredAt": "2026-01-15T12:00:00Z"
}
```

La respuesta `200` incluye `typeId`, `definitionId`, `subsystemId`,
`valueType`, `unit` y `sourceId`. El subsistema puede ser nulo.
Con `VALID`, Gestión exige una marca UTC terminada en `Z` y busca la
fuente vigente en ese instante, con el inicio inclusivo y el fin exclusivo.
Con `INVALID`, la marca puede ser nula y `sourceId` es nulo. La conservación
de la marca original y la clasificación `REVIEW` corresponden a Registros
durante la recepción.

Gestión devuelve `400` si la solicitud es inválida, `401` si falla la
autenticación interna, `404` si falta el contexto requerido y `503` si
el catálogo está indisponible. Registros distingue la entrada inválida y
el contexto inexistente de los fallos de comunicación o de servicio.

## Registros y MongoDB

`provision-records` comprueba o prepara la cuenta `records_app`, el índice
único por `(instanceId, recordId)` y el índice de ocurrencias para las últimas
lecturas. Los índices de sesiones permiten buscar por identidad, orden de
ciclo, secuencia de productor, definición y ocurrencia. La colección
`work_session_activity` exige una secuencia de actividad única por Instancia
y UUID de ciclo. La cuenta puede leer, insertar y actualizar los originales,
los metadatos de visibilidad y la actividad. El aprovisionamiento amplía
solo los roles anteriores reconocidos y conserva las credenciales de los
volúmenes existentes. El proceso se
detiene si encuentra un rol, una contraseña o un índice incompatibles.

```sh
docker compose -f infrastructure/platform/compose.yaml logs provision-records
```

Registros confirma la inserción con escritura en el journal de MongoDB.
Al reconocer un reenvío o detectar un conflicto, verifica la durabilidad del
original mediante una actualización efectiva de un metadato técnico del mismo
documento. El contenido contractual, el contexto y la primera recepción
permanecen intactos. Si falla esa confirmación, el resultado interno
queda disponible para reintentar. El límite por operación de MongoDB
es de 5 segundos y se configura con `pfc.records.storage-operation-timeout-ms`.

## Sesiones de trabajo

Actualizar Gestión, Registros, el aprovisionamiento de MongoDB y Gateway
antes de activar v2 en Station. Mantener un único proceso de Registros en P1.
Respaldar las bases existentes antes de migrar y evitar escritores de
versiones distintas durante la actualización. La migración V7 de Gestión
crea la relación de productor único por Instancia. Las credenciales
anteriores conservan el acceso v1 y requieren una designación explícita
para emitir v2. Con una credencial vigente con `RECORDS_WRITE`, ejecutar
desde la raíz, ajustando el chasis y el productor de ejemplo.

```sh
docker compose -f infrastructure/platform/compose.yaml run --rm --no-deps management assign-session-producer 000123 station-01
```

Repetir la misma designación es idempotente. La revocación impide nuevos
envíos y conserva la identidad histórica. El comando rechaza el reemplazo
por otro productor. Resolver la continuidad de los contadores antes de
cambiar de productor o recuperar un dispositivo que perdió su estado.
Seguir la [operación del auxiliar](../auxiliary/README.md#ciclos-de-alimentación-y-sesiones-de-trabajo)
para habilitar el envío y simular encendidos y apagados.

Para los originales v2 y `POST /integration/v1/work-sessions/activity`,
Registros comprueba la autorización y la designación mediante
`POST /internal/v1/station-authorizations/check-session-producer`.
En un lote mixto, un productor con permiso ordinario puede enviar v1.
Sus elementos v2 se rechazan individualmente si carece de designación.
El contacto técnico general se distingue de la actividad de sesión.

La señal requiere el inicio operativo del último ciclo, sin cierre, y una
secuencia creciente. El servidor responde `204` tras guardar la evidencia,
`409` si resulta incompatible, repetida o fuera de vigencia y `503` ante
indisponibilidad. Station genera una señal nueva al recuperar el enlace.
Las duraciones de prueba se configuran en el entorno de Compose.

| Variable | Valor inicial | Uso |
| --- | --- | --- |
| `PFC_SESSIONS_INACTIVITY` | `PT60M` | Plazo desde la recepción de la última señal válida |
| `PFC_SESSIONS_ACTIVITY_MAX_AGE` | `PT1M` | Antigüedad máxima a la recepción |
| `PFC_SESSIONS_CLOCK_SKEW` | `PT10S` | Adelanto máximo del reloj de Station |
| `STATION_SESSIONS_ACTIVITY_INTERVAL` | `PT5M` | Cadencia prevista en ambos proyectos |

Usar el mismo intervalo al desplegar ambos proyectos. Registros exige que
la suma de cadencia, antigüedad máxima y adelanto sea menor que el plazo
de inactividad. Cada señal conserva su vencimiento según la política que
regía al recibirla. Las tolerancias son parámetros del prototipo.

En MongoDB independiente, la reserva de publicación usa la revisión de
visibilidad previa a la validación. Guarda la intención en el journal,
materializa una única vez el original o la señal y libera la reserva.
Tras una interrupción, Registros recupera la reserva antes de validar un
nuevo envío v2 o emitir un corte. Los pendientes v1 siguen siendo legibles.
Los cortes anteriores conservan su vista ante llegadas tardías.

La [proyección interna](../../docs/contratos/sesiones/README.md#reconciliación-al-corte)
deriva el estado y la procedencia del cierre de los originales visibles.
Conserva los datos v1 y los originales en revisión fuera de las sesiones.

### Vigencia de las mediciones

Registros calcula la vigencia de cada última lectura al consultar, tanto
por máquina como por sesión. Compara la diferencia entre `asOf` y
`occurredAt` con el umbral de la variable. Antes del límite devuelve
`CURRENT` y desde el límite inclusive devuelve `STALE`. Sin regla o ante
una ocurrencia futura devuelve `UNKNOWN`. La recepción tardía y el contacto
de Station no modifican la edad ni la calidad del registro.

| Variable de entorno de Registros | Medición | Predeterminado en Compose |
| --- | --- | --- |
| `PFC_RECORDS_FRESHNESS_RPM` | RPM del motor | `PT2M` |
| `PFC_RECORDS_FRESHNESS_COOLANT` | Temperatura del refrigerante | `PT2M` |

Los dos minutos son provisionales para la simulación que registra cada
minuto. No están validados en máquina. Se puede configurar cada duración
positiva en formato ISO 8601, por ejemplo `PT30S` para una prueba con
registros cada seis segundos. Para desactivar una regla, asigna una cadena
vacía. Fuera de Compose, una variable sin configurar deja la vigencia sin
determinar. Aplica los cambios recreando el servicio `records`.

### Consulta autorizada por sesión

Las cinco consultas GET parten de `/api/v1/machines/{chassis}/work-sessions`.
Conservar el chasis como texto. Cada solicitud requiere la cookie
`PFC_SESSION` y una autorización vigente para esa máquina, incluso al
continuar una página o reutilizar un corte.

| Ruta relativa | Resultado |
| --- | --- |
| Colección | Lista por ordinal descendente. Admite `from`, `to`, `page` y `size`. |
| `/latest` | Sesión de mayor ordinal visible, incluso sin mediciones o pendiente de confirmación. Si no hay sesiones devuelve `session: null`. |
| `/{workSessionId}` | Estado, inicio, fin y duración en segundos. Los límites desconocidos y la duración indeterminada quedan en `null`. |
| `/{workSessionId}/measurements/latest` | Última medición por variable del ciclo completo, con su calidad. |
| `/{workSessionId}/measurements/history` | Serie paginada de una `definitionId`, con intervalo opcional. |

Omitir `asOf` para abrir una consulta. Reenviar el instante recibido en las
cinco rutas para mantener el estado, los límites y las mediciones del mismo
corte. Una consulta nueva incorpora correcciones, nuevos ciclos y el
vencimiento de la actividad. El último contacto general de la máquina
se obtiene por separado.

El listado agrupa los originales operativos v2 visibles por ciclo antes de
filtrar. Por ello, un ciclo posterior fuera del rango también cierra los
anteriores. Un ciclo intersecta `[from, to)` si su primera ocurrencia conocida
es anterior a `to` y su fin es igual o posterior a `from`. En ciclos abiertos
se usa el corte como extremo para la búsqueda.

El histórico sin fechas selecciona la sesión por identidad e incluye
la última muestra aunque coincida con el cierre. Con ambas fechas UTC
terminadas en `Z` recorta las ocurrencias a `[from, to)`. Admite las mismas
variables, orden y paginación que el [histórico general](#histórico-autorizado).
Una sesión vacía devuelve `items: []` en las dos consultas de mediciones.

Los errores de parámetros o de corte devuelven `400`. Una sesión web
ausente o vencida devuelve `401` y la falta de acceso al chasis, `403`.
Una vez autorizado el chasis, los UUID inexistentes, ajenos o invisibles al
corte reciben el mismo `404`. Un fallo interno devuelve `500`. Las respuestas
llevan `Cache-Control: no-store`. Ver los [ejemplos del contrato](../../docs/contratos/web/ejemplos/).

## Recepción de DATA y eventos de ciclo

Station envía un objeto JSON con el arreglo `records` a
`POST /integration/v1/records` usando su credencial `Authorization: Bearer`.
En el despliegue, la entrada es HTTPS. La respuesta `200` contiene el arreglo
`results`, en el orden del envío.

| Estado por registro | Significado |
| --- | --- |
| `ACCEPTED` | MongoDB confirmó un original nuevo. |
| `ALREADY_STORED` | MongoDB confirmó un original existente con el mismo contenido. |
| `REJECTED` | El elemento tiene un error definitivo y la respuesta incluye el motivo. |
| `RETRY` | Un impedimento transitorio deja el registro pendiente de reenvío. |

Cada resultado lleva el `recordId` original. Las confirmaciones incluyen
`storageClass` con `OPERATIONAL` o `REVIEW`. El reenvío mantiene contenido,
identificador y ocurrencia, y conserva la primera recepción. Un registro con
tiempo inválido conserva la marca enviada o `null` y queda en `REVIEW`.

La ruta devuelve `400` si el lote no se puede interpretar o contiene un
elemento sin identificador utilizable, `401` si falta o es inválido el formato
de la credencial, `403` si no autoriza el ámbito y `503` si Gestión no está
disponible para autorizar y registrar el contacto. El límite de entrada es
de 65 536 bytes y 100 registros, configurable con
`pfc.records.ingestion.max-body-bytes` y `pfc.records.ingestion.max-records`.
Un lote demasiado grande devuelve `413` y un tipo de contenido distinto de
JSON devuelve `415`.

## Últimas lecturas autorizadas

`GET /api/v1/machines/{chassis}/measurements/latest` verifica en Gestión
la sesión web y el acceso vigente a la máquina. Devuelve `401` ante sesión
ausente o inválida, `403` ante acceso denegado y `500` ante un fallo interno.
La respuesta exitosa lleva `Cache-Control: no-store` y devuelve un `asOf`
UTC y las lecturas operativas disponibles.

Registros elige por ocurrencia y desempata por el mayor `recordId`
lexicográfico. Conserva el contexto histórico y presenta un valor nulo si
la calidad es distinta de válida.

El corte se conserva mediante metadatos durables que ordenan las marcas
de visibilidad y las consultas. Los originales con recepción anterior que
se confirman después del corte quedan fuera de ese corte. El entorno central
ejecuta una instancia de Registros que coordina las publicaciones y las
lecturas sobre MongoDB standalone.

## Histórico autorizado

`GET /api/v1/machines/{chassis}/measurements/history` consulta una variable por
vez. Conservar el chasis textual, incluidos los ceros iniciales. Registros
comprueba con Gestión la sesión `PFC_SESSION` y el acceso vigente en cada
página. El corte de visibilidad no concede acceso.

Ejemplo para la primera página de la hora simulada con una sesión vigente

```http
GET /api/v1/machines/000123/measurements/history?definitionId=engine.rpm&from=2026-01-15T12:00:00Z&to=2026-01-15T13:00:00Z
```

- `definitionId` admite `engine.rpm` o `engine.coolant_temperature`.
- `from` y `to` son instantes UTC terminados en `Z`. Se filtra por ocurrencia
  desde `from` inclusive hasta `to` exclusivo y se ordena por ocurrencia y
  luego por `recordId`, ambos ascendentes.
- `page` comienza en 1 y `size` admite de 1 a 100. Por defecto se devuelven
  hasta 20 mediciones de la primera página.
- Para iniciar una consulta se puede omitir `asOf`. Para continuar, enviar
  el mismo `asOf` en todas las páginas y variables. También se puede usar
  el corte de `latest`. Las confirmaciones posteriores requieren un corte nuevo.

La respuesta incluye `asOf`, `page`, `size`, `total` e `items`. Una página
fuera de rango devuelve `200` con `items` vacío y conserva el total del filtro.
Los parámetros inválidos o repetidos y los cortes futuros devuelven `400`.
Se aplican los mismos errores de sesión, acceso y servicio que en `latest`.
Las respuestas llevan `Cache-Control: no-store`. Ver el
[contrato web](../../docs/contratos/web/openapi.yaml) y la
[prueba integrada](../auxiliary/README.md#aceptación-integrada-de-p1-05).

## Resguardo de configuración

Conservar una copia cifrada de la configuración junto al procedimiento de
recuperación de los volúmenes. Desde Bash, elegir una ruta nueva para el
archivo `resguardo` en un directorio restringido fuera del repositorio.
GnuPG solicita la frase de paso de forma interactiva.

```bash
(
  set -euo pipefail
  umask 077
  resguardo=/ruta/protegida/pfc-configuracion.tar.gpg
  tar -C .runtime/platform -cf - secrets |
    gpg --symmetric --cipher-algo AES256 --output "$resguardo"
)
```

Para recuperar los archivos, descomprimir la copia propia en un directorio
vacío y restringido. Revisar permisos y correspondencia con el entorno antes
de copiarla a `.runtime/platform`. Conservar las contraseñas asociadas a los
volúmenes ya inicializados.

```bash
(
  set -euo pipefail
  umask 077
  resguardo=/ruta/protegida/pfc-configuracion.tar.gpg
  recuperacion=$(mktemp -d)
  gpg --decrypt "$resguardo" | tar -xpf - -C "$recuperacion"
  printf '%s\n' "$recuperacion"
)
```

Este resguardo contiene las contraseñas de inicialización y la de Gestión. El respaldo de datos
de PostgreSQL, MongoDB y SQLite requiere su propia operación.

## Construcción, arranque y diagnóstico

```sh
docker compose -f infrastructure/platform/compose.yaml config --quiet
docker compose -f infrastructure/platform/compose.yaml up --build --wait --wait-timeout 180
docker compose -f infrastructure/platform/compose.yaml ps
```

Para consultar el frontend desde el host Docker:

```sh
curl -fsS http://localhost:8095/
```

Para consultar las sondas internas de las aplicaciones Java:

```sh
docker compose -f infrastructure/platform/compose.yaml exec -T nginx curl -fsS http://management:8081/actuator/health
docker compose -f infrastructure/platform/compose.yaml exec -T nginx curl -fsS http://records:8082/actuator/health
docker compose -f infrastructure/platform/compose.yaml exec -T nginx curl -fsS http://gateway:8080/actuator/health
```

Para diagnosticar un servicio, consultar su estado con `ps` y revisar sus
logs. Por ejemplo:

```sh
docker compose -f infrastructure/platform/compose.yaml logs --tail 100 postgres
```

## Parada y recreación

La parada temporal conserva los contenedores. Para detenerlos y volver a
arrancar:

```sh
docker compose -f infrastructure/platform/compose.yaml stop
docker compose -f infrastructure/platform/compose.yaml start --wait
```

Con las imágenes ya construidas, recrear los contenedores con:

```sh
docker compose -f infrastructure/platform/compose.yaml up --no-build --force-recreate --wait --wait-timeout 180
```

Para retirar los contenedores y las redes del central, conservar sus volúmenes
nombrados con el siguiente comando:

```sh
docker compose -f infrastructure/platform/compose.yaml down
```

Usar el mismo nombre de proyecto Compose, los mismos volúmenes y las
contraseñas asociadas para volver a montar los datos existentes. Si se indicó
un nombre con `-p`, repetirlo en cada operación. La opción `down --volumes`
elimina los volúmenes del proyecto. La recreación conserva los datos en el
mismo almacenamiento local. El respaldo independiente requiere una copia
separada de los datos y un procedimiento de restauración.
