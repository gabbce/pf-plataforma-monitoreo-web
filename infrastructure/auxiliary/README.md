# Entorno Docker del auxiliar de Station

El proyecto Compose `pfc-auxiliary` ejecuta el módulo `station/auxiliary` en
una red propia, sin publicar puertos ni montar volúmenes del entorno central.
En Docker Desktop llega a la entrada publicada por NGINX a través del host
(`http://host.docker.internal:8095/`). El estado de salud local depende
del auxiliar y su SQLite, de forma que la parada del central permite
seguir operando el auxiliar.

La imagen se construye con Maven Wrapper y Eclipse Temurin 25. El proceso Java
se ejecuta con UID y GID `10001`. El volumen `pfc-auxiliary_sqlite_data` se
monta en `/var/lib/station`, donde el auxiliar abre `station.sqlite` con
SQLite JDBC 3.54.1.0. La ruta se define mediante la propiedad
`station.storage.sqlite-path`. El arranque normal requiere una base provisionada.
El servicio comprueba la salud mediante HTTP y consulta el archivo sin crearlo.
Los comandos `simulate` y `resume-simulation` se ejecutan sin servidor HTTP.
En esos contenedores Compose comprueba que el proceso de simulación esté activo
y que el archivo SQLite tenga contenido y permisos de lectura y escritura.
Para verificar el avance de la adquisición, comparar la posición que informa
`simulation-status` en dos instantes.

Para comprobar la inicialización repetida y la configuración antes de
generar mediciones, seguir el [guion de demostración de P1](../../docs/guion-demostracion-p1.md).
Para verificar una sola sesión de 120 DATA, el reenvío y la recreación
de todos los servicios centrales, ejecutar la
[corrida principal](../../docs/guion-demostracion-p1.md#verificar-la-corrida-y-la-persistencia-central).

## Aceptación integrada de P1-05

Desde la raíz, con Python 3.10 o posterior, curl y Docker Desktop con Compose
en Linux/WSL, dejar libre `127.0.0.1:8095` y ejecutar:

```sh
python3 infrastructure/auxiliary/test_compose.py
```

Si el puerto está ocupado, elegir uno local libre mediante
`PFC_TEST_PORT=18095 python3 infrastructure/auxiliary/test_compose.py`
(Compose 2.24.4 o posterior para reemplazar la publicación de puertos).

Reservar una red IPv4 privada /24 libre para las cinco subredes temporales
/27. El valor predeterminado es `10.251.111.0/24`. Si ya está en uso, definir
`PFC_TEST_SUBNET` con otro rango libre antes de ejecutar la prueba.

El verificador construye las imágenes, crea dos proyectos con sufijo aleatorio
y genera secretos temporales. No requiere preparar las bases de desarrollo.
Usa la entrada HTTP local de NGINX desde `host.docker.internal`. En la demo
configurar `STATION_PLATFORM_URL` con el origen HTTPS de la plataforma y un
certificado de confianza. La prueba local no verifica el despliegue remoto.

El verificador detiene solo el NGINX de prueba y genera la hora completa
sin enlace. Recrea el auxiliar con el mismo volumen y comprueba los 120
pendientes. Aísla los intentos con credenciales incorrectas y vuelve a
iniciar la sincronización sin conexión ni corrida activa. Al restablecer la
entrada espera las confirmaciones automáticas. Desde el host inspecciona una
copia de SQLite y consulta las bases de prueba mediante sus contenedores.
El auxiliar se comunica únicamente por la API. El verificador compara cada
original con el [escenario](../../station/auxiliary/src/main/resources/engine-scenario.json),
consulta las dos últimas lecturas con una sesión de Servicio Técnico y
comprueba la primera recepción antes y después del reenvío.

Con el corte de las últimas lecturas recorre las tres páginas de 20 mediciones
de cada variable por la API histórica. Contrasta los datos con los originales
y comprueba una página fuera de rango y un chasis sin ceros iniciales. Entre
dos páginas revoca el permiso de lectura del rol técnico en la base temporal
de Gestión y exige un `403` con la misma sesión y el mismo corte.

Los casos de diez minutos, ritmo real y ejecución continua se generan aparte.
Para el intervalo real de seis segundos se compara el inicio registrado en
SQLite con la marca de Docker del mensaje de finalización. Se excluye el
arranque de la JVM. El reloj controlado de `SimulationTests` permite
comprobar también los instantes de lectura y el límite exclusivo.
Se interrumpe la ejecución continua para recuperar su avance y se verifica
que una parada explícita impida otra reanudación.

El mismo verificador designa al productor y activa las sesiones de P1-06.
Comprueba un ciclo de una hora con 120 mediciones, pulsos automáticos y
apagado, el encendido siguiente y el reenvío de la corrida anterior. Consulta
las cinco rutas web por sesión, conserva el corte anterior al nuevo encendido
y contrasta ambas series paginadas con los originales v2. Comprueba el
intervalo del último minuto, la sesión sin mediciones y la revocación de
lectura entre páginas. Verifica también los límites de una segunda credencial
de Station sin designación. El rechazo de configuración y la revocación se
realizan en las bases de prueba. El proceso termina
con código distinto de cero ante un fallo. Al salir desmonta los dos proyectos
temporales y elimina sus volúmenes e imágenes locales.

### Recorrido manual

1. [Preparar la plataforma](../platform/README.md), cargar el catálogo y las
   cuentas de demostración. Aprovisionar desde el inicio los tres permisos
   indicados en [Configuración inicial de Station](../platform/README.md#configuración-inicial-de-station).
   Si la identidad existente tiene permisos parciales, usar otro productor
   con su propio secreto y volumen nuevo. El alta repetida no amplía permisos.
2. Seguir la provisión local y la preparación de configuración de esta guía.
   Consultar `configuration-status` y comprobar una versión aplicada con
   `pendingReports=0`.
3. Ejecutar la simulación de una hora y conservar el identificador en
   `RUN_ID`. Consultar `simulation-status --simulation.id="${RUN_ID:?}"`.
   Conservar el volumen al [recrear el servicio](#parada-y-recreación).
4. Con enlace disponible, ejecutar `send-pending --simulation.id="${RUN_ID:?}"`
   y consultar la ficha de `000123` como Servicio Técnico. Comprobar las
   últimas lecturas de RPM y temperatura del minuto 59.
5. Ejecutar `resend-run --simulation.id="${RUN_ID:?}"` y comprobar que la
   ficha conserva las mismas lecturas. El contador `confirmed` agrupa altas y
   reenvíos. El verificador distingue los resultados por identificador en
   SQLite y comprueba que siguen existiendo exactamente 120 originales.

## Aceptación integrada de P1-06

Usa los mismos requisitos de Compose, puerto y subred que P1-05. Prepara
[Node y las dependencias del frontend](../../frontend/README.md#requisitos)
e instala Chromium con `npm --prefix frontend exec -- playwright install chromium`.
Con el puerto y la subred del ejemplo libres, ejecuta desde la raíz

```sh
PFC_TEST_PORT=18146 PFC_TEST_SUBNET=10.251.146.0/24 \
  python3 infrastructure/auxiliary/test_work_sessions.py
```

Cada ejecución crea dos proyectos temporales. Al terminar, incluso ante un
fallo de las comprobaciones, elimina sus contenedores, redes, volúmenes e
imágenes locales del proyecto. No utiliza las credenciales ni las bases de
la demo.

El verificador contrasta la hora de referencia del 15 de enero de 2026,
de 12 a 13 UTC, con los originales de SQLite y MongoDB. Cuenta por separado
los eventos y las 60 mediciones por variable. Tras recrear Registros, abre un
segundo ciclo sin mediciones y reenvía la hora anterior. Comprueba el corte
original, los límites, los identificadores, los valores y la paginación por
la API y con Chromium a través de NGINX.

Para medir la respuesta utiliza un usuario de Servicio Técnico en una página
ya cargada a 1366 × 820 px. Alterna las dos variables en cinco consultas sin
concurrencia. Cronometra desde el clic en «Consultar» hasta que el gráfico
tiene los 60 puntos, la tabla presenta la primera página de 20 filas y el
navegador ha tenido oportunidad de pintarlos. Informa las muestras, mediana
y máximo en milisegundos junto al objetivo provisional de 2000 ms. El tiempo
excluye el ingreso y la carga inicial. El intervalo de actualización de la
ficha es independiente de esta medición. La prueba local no caracteriza la
capacidad bajo carga ni el rendimiento del despliegue remoto.

Después de un corte simulado, inicia una corrida continua con la ficha
abierta y otra selección histórica fija. Para acortar la prueba, registra
ambas variables cada 4 s, sincroniza cada segundo, emite actividad cada 2 s
y aplica umbrales de vigencia de 15 s para RPM y 20 s para temperatura.
Son parámetros exclusivos de la simulación. Desconecta solo la red del
emisor temporal y comprueba la pérdida de vigencia y el aumento de la
antigüedad de las mismas muestras. Durante el corte, `simulation-status`
lee el avance persistido en SQLite. Los registros nuevos del mismo proceso
quedan sin entregar mientras el conjunto central permanece estable.
Se comprueba en otra pestaña que el histórico conserva temperatura,
intervalo y puntos, sin repetir la consulta. Para ambas variables
exige muestras cuya ocurrencia esté dentro del corte de enlace y cuya
recepción sea posterior al último instante observado sin conexión. Repite
el corte al apagar y comprueba la entrega del cierre en el siguiente
encendido. El nuevo inicio puede verse antes de su primera señal de
actividad. El verificador espera hasta 30 s a que ese mismo ciclo pase a
En curso, sin cambiar el umbral de actividad del producto.
Revoca el permiso de consulta y verifica la retirada de los datos
de la ficha. Por último, contrasta la cola local confirmada con los originales
almacenados en la plataforma.

Para obtener capturas sin sobrescribir archivos previos, consultar la
[regeneración opcional de evidencia de P1](../../docs/cobertura-p1.md#regeneración-opcional).

Complementan el recorrido las pruebas con reloj controlado de Gestión
y Registros, las de Station con transporte interrumpido o confirmación
perdida y las [pruebas de interfaz](../../docs/guia-frontend.md#verificar-los-recorridos)
con respuestas controladas. Esos escenarios se ejecutan por separado para
conservar la hora de referencia y reproducir los límites temporales sin
esperas reales de horas o días.

## Recuperación sin corrida activa

Con los requisitos de P1-05, elegir un puerto y una red libres y ejecutar
desde la raíz del repositorio.

```sh
PFC_TEST_PORT=18162 PFC_TEST_SUBNET=10.251.162.0/24 \
  python3 infrastructure/auxiliary/test_recovery.py
```

El [verificador](test_recovery.py) usa proyectos y volúmenes temporales
propios, con la misma limpieza que P1-06. Genera dos pares de mediciones
en una misma sesión de trabajo, a las 23:59 y las 00:00 de Argentina.
Desconecta el contenedor de adquisición y consulta SQLite entre corridas
acotadas, sin escritores activos. La cola pasa de cero a dos y a cuatro
pendientes. La web sigue disponible y todavía no muestra mediciones.

Antes de reiniciar el emisor se cambia la fuente de RPM en Gestión a partir
de medianoche y se aplica una configuración nueva en Station. El adaptador
de prueba envía primero la segunda medición de RPM a la API real y retiene
la confirmación. La plataforma ya tiene ese original y Station aún lo
considera pendiente. El reinicio del software conserva el ciclo de
alimentación y activa la sincronización sin iniciar otra adquisición.

Se esperan tres altas y un reenvío reconocido. La lectura anterior a
medianoche conserva `rpm-b`, la de medianoche usa `rpm-c` y ambas mantienen
la versión aplicada al adquirirlas. La consulta con el corte previo sigue
mostrando una sola muestra. El histórico actualizado incorpora las tardías
sin desplazar las más recientes del resumen. Un cambio de valor con el
mismo identificador debe producir `RECORD_ID_CONFLICT` y dejar intactos
el original y su primera recepción.

## Provisión local

Usar un volumen por Instancia. El ejemplo conserva los ceros del chasis.
Elegir el mismo par Instancia/productor que se provisionó en Gestión. Esta
operación local no genera credenciales ni modifica los permisos centrales.

En una instalación nueva o sobre el archivo SQLite válido y sin tablas de
la versión anterior, ejecutar desde la raíz con Docker en funcionamiento.

```sh
export STATION_INSTANCE_ID=000123
export STATION_PRODUCER_ID=station-01
docker compose -f infrastructure/auxiliary/compose.yaml build auxiliary
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps auxiliary \
  provision-storage /var/lib/station/station.sqlite "$STATION_INSTANCE_ID" "$STATION_PRODUCER_ID"
```

Compose usa esos identificadores por defecto. Si se cambian, conservarlos en
el entorno en cada recreación. La provisión repetida con el mismo par verifica
la base sin reiniciar la secuencia. Si falta un archivo ya usado, verificar
primero el montaje y recuperar el volumen original o un respaldo coherente.
Crear otra base para el mismo productor perdería la continuidad.

## Preparación de la configuración

Preparar el catálogo y la credencial según la [guía de Gestión](../platform/README.md#configuración-inicial-de-station).
El productor debe tener `CONFIGURATION_READ` y `CONFIGURATION_RESULTS_WRITE`.
Para enviar DATA necesitará también `RECORDS_WRITE`. La identidad local y la
provisionada en Gestión deben coincidir, incluidos los ceros del chasis.

En desarrollo, Compose usa la entrada HTTP local de NGINX por
`host.docker.internal:8095`. Para una plataforma externa, definir
`STATION_PLATFORM_URL` con el origen HTTPS sin credenciales ni ruta.
El cliente no sigue redirecciones y solo admite HTTP para el host de Docker
y el equipo local. Los tiempos de conexión y solicitud son 5 y 10 segundos
por defecto. Se pueden ajustar con `--station.connect-timeout=5s` y
`--station.request-timeout=10s` después del nombre del comando.

Usar un archivo de secreto fuera del repositorio, con los 64 caracteres
hexadecimales de la credencial en minúsculas, accesible por el UID 10001.
Montarlo en modo de solo lectura para el servicio de sincronización y los
comandos que se comunican con la plataforma.
No usar directamente el archivo cifrado de la guía de Gestión.

```sh
export STATION_SECRET_PATH=/ruta/protegida/station-token
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps \
  -v "${STATION_SECRET_PATH:?}:/run/secrets/station_token:ro" auxiliary prepare-configuration
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps auxiliary configuration-status
```

`prepare-configuration` reenvía los informes pendientes y consulta la versión
efectiva. Comprueba el destinatario, la vigencia UTC con fin exclusivo y los
cuatro intervalos de RPM y temperatura de P1. Los intervalos son segundos
enteros positivos y el registro no puede ser más frecuente que la lectura.
La vigencia de la oferta se evalúa con el reloj UTC del equipo, independiente
de la fecha del escenario. El reloj debe estar sincronizado antes de preparar.

Una aplicación válida y el informe `APPLIED` se confirman juntos en SQLite.
Si se rechazan parámetros identificables se conserva la aplicación anterior y
se informa `REJECTED` con el motivo. Una respuesta ilegible, una Instancia ajena
o una versión con contenido contradictorio interrumpen la preparación sin
sustituir la configuración. Ante un error de preparación el comando termina
con código distinto de cero. Consultar el estado local para distinguir un
rechazo de una aplicación con informe aún pendiente.

Solo `204` confirma el informe. Ante una respuesta perdida, reintentar sin
generar otro identificador ni modificar la marca temporal guardada.

```sh
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps \
  -v "${STATION_SECRET_PATH:?}:/run/secrets/station_token:ro" auxiliary retry-configuration
```

`configuration-status` consulta SQLite sin conexión ni secreto y muestra
la versión aplicada y la cantidad de informes pendientes. Con `NONE` falta
la primera configuración y la generación dependiente queda inhabilitada.
La última configuración aplicada se recupera sin repetir la provisión ni
exigir una nueva conexión. Estos comandos no inician la simulación.

## Sincronización automática de DATA

Tras provisionar SQLite y preparar la configuración, exportar
`STATION_SECRET_PATH` como ruta absoluta al archivo de la credencial con
permiso `RECORDS_WRITE`. En Bash, desde la raíz:

```bash
export STATION_SECRET_PATH=/ruta/protegida/station-token
sync_station=(docker compose -f infrastructure/auxiliary/compose.yaml -f infrastructure/auxiliary/compose.sync.yaml)
"${sync_station[@]}" up -d --build --wait
"${sync_station[@]}" logs --tail 50 -f auxiliary
```

El servicio Java busca pendientes al arrancar y al terminar cada espera.
Funciona aunque no haya una simulación activa. Se puede iniciar la generación
desde otra consola con los comandos de [simulación](#simulación-de-mediciones)
del Compose base, sin montar el secreto en el generador. Ambos contenedores
deben compartir el proyecto y volumen. Cerrar el seguimiento de logs con
Ctrl+C deja el servicio activo. Para detenerlo y volver a iniciarlo:

```bash
"${sync_station[@]}" stop
"${sync_station[@]}" start --wait
```

Usar ambos archivos también al recrear el servicio. Aplicar únicamente el
Compose base con `up` vuelve al funcionamiento local sin envío automático.
Fuera de Compose se habilita con `station.records.enabled=true` en el servicio
web del auxiliar, con la ruta SQLite, identidad, URL y archivo de credencial
configurados. Los procesos de consola nunca arrancan el sincronizador.

| Variable de entorno del servicio | Predeterminado | Uso |
| --- | --- | --- |
| `STATION_RECORDS_INTERVAL` | `5s` | Espera mínima tras cada ciclo. No cambia los intervalos de lectura ni de registro. |
| `STATION_RECORDS_MAX_RECORDS` | `100` | Máximo por selección y solicitud. |
| `STATION_RECORDS_MAX_BYTES` | `65536` | Máximo de bytes del cuerpo JSON por solicitud. |
| `STATION_RECORDS_ATTEMPTS` | `3` | Intentos por lote, entre 1 y 10. |
| `STATION_RECORDS_RETRY_DELAY` | `1s` | Espera inicial positiva entre reintentos. |
| `STATION_RECORDS_MAX_RETRY_DELAY` | `30s` | Tope de espera creciente, al menos igual al valor inicial. |

Cada ciclo recorre una página de pendientes por secuencia hasta un límite
fijado al comenzar el recorrido. Si hay registros nuevos, prioriza además
una página de los más recientes. Con los valores predeterminados se eligen
hasta 200 originales distintos por ciclo. Los límites por bytes y las
respuestas HTTP 413 pueden subdividir cada selección. El cursor avanza aun
si una medición sigue sin confirmación y vuelve al principio tras el recorrido.
Al reiniciar, la selección se reconstruye desde SQLite.

Un solo emisor ordinario utiliza la base durante cada ciclo o comando de envío.
El bloqueo del sistema operativo sobre `station.sqlite.delivery.lock`
se libera al cerrar el canal o terminar el proceso. No borrar el archivo
mientras esté en uso. Si el servicio encuentra otro emisor, espera al ciclo
siguiente. Si un comando manual encuentra el bloqueo, informa el conflicto
y termina sin enviar. La adquisición puede seguir escribiendo en SQLite.

Los logs resumen confirmaciones, rechazos y respuestas pendientes. Un rechazo
queda disponible para revisión en `delivery_result`. Ante un 413 individual,
el servicio identifica el original y continúa con los demás. Ante HTTP 401
o 403 comprobar credencial, identidad y permisos. Se interrumpe ese ciclo y
se vuelve a leer la credencial en el próximo intento. Los fallos repetidos
aumentan la espera hasta el tope configurado, respetando el intervalo mínimo.
La parada interrumpe la espera o el intercambio y conserva lo no confirmado.
La preparación y los informes de configuración mantienen sus comandos propios.

## Arranque y diagnóstico

Ejecutar desde la raíz del repositorio, con Docker en ejecución.
Para trabajar sin envío automático se puede iniciar el proyecto auxiliar de forma independiente.

```sh
docker compose -f infrastructure/auxiliary/compose.yaml up --build --wait
docker compose -f infrastructure/auxiliary/compose.yaml ps
docker compose -f infrastructure/auxiliary/compose.yaml logs --tail 100 auxiliary
```

Para consultar la salud local o comprobar la conectividad HTTP cuando el
central esté disponible:

```sh
docker compose -f infrastructure/auxiliary/compose.yaml exec -T auxiliary curl -fsS http://127.0.0.1:8090/actuator/health
docker compose -f infrastructure/auxiliary/compose.yaml exec -T auxiliary curl -fsS http://host.docker.internal:8095/
```

## Parada y recreación

Para detener temporalmente el auxiliar y volver a arrancarlo:

```sh
docker compose -f infrastructure/auxiliary/compose.yaml stop
docker compose -f infrastructure/auxiliary/compose.yaml start --wait
```

Con la imagen ya construida, recrear el contenedor con:

```sh
docker compose -f infrastructure/auxiliary/compose.yaml up --no-build --force-recreate --wait
```

Para retirar el contenedor y su red, conservar el volumen SQLite con:

```sh
docker compose -f infrastructure/auxiliary/compose.yaml down
```

Mantener el mismo nombre de proyecto Compose al iniciar o recrear el
contenedor permite volver a montar el mismo volumen. Si se indicó un nombre
con `-p`, repetirlo en cada operación. La opción `down --volumes` elimina
el volumen SQLite del proyecto. Conservar el volumen mantiene el archivo
`station.sqlite` en el mismo almacenamiento. El respaldo independiente
requiere una copia separada y un procedimiento de restauración.

## Ciclos de alimentación y sesiones de trabajo

El auxiliar implementa el [contrato de sesiones](../../docs/contratos/sesiones/README.md).
Para usar v2 con la plataforma de P1, actualizar primero los servicios,
[designar el productor en Gestión](../platform/README.md#sesiones-de-trabajo)
y detener cualquier simulación v1 antes de iniciar el ciclo. Sin asignación,
la credencial de envío ordinario resulta insuficiente para v2. El auxiliar
conserva `STATION_SESSIONS_ENABLED=false` como valor inicial para instalaciones
anteriores. Activar la opción en todas las consolas del mismo proyecto,
incluido el proceso de sincronización. Mantenerla activa mientras se usen
ciclos o haya pendientes vinculados.

La suite del módulo utiliza un receptor HTTP local y bases temporales.
Se ejecuta desde la raíz con
`./mvnw -pl station/auxiliary -am verify`.

Al abrir una base SQLite anterior, el auxiliar migra el esquema local a
`user_version=3` en una transacción. Detener los procesos antiguos y respaldar
el volumen antes de actualizar. Conservar el chasis y el productor. Los
originales v1 mantienen formato, secuencia, configuración y entregas.
Una corrida anterior interrumpida puede completarse o detenerse antes de
activar el primer ciclo. Nunca se le atribuye una sesión retroactivamente.
Para volver a una versión anterior del auxiliar se necesita un respaldo
compatible. Proteger también los nuevos pendientes antes de cualquier cambio.

### Operación por consola

Ejemplo de una hora acelerada con fechas de prueba. Partir de la base
provisionada y la configuración preparada. Definir `STATION_PLATFORM_URL`
y `STATION_SECRET_PATH` para la plataforma de prueba y su credencial. Mantener
esas variables y el mismo proyecto Compose en las consolas que se utilicen.

```bash
export STATION_SESSIONS_ENABLED=true
station=(docker compose -f infrastructure/auxiliary/compose.yaml -f infrastructure/auxiliary/compose.sync.yaml)
"${station[@]}" up -d --build --wait
aux() { "${station[@]}" run --rm --no-deps auxiliary "$@"; }
aux power-on --simulation.at=2026-01-15T12:00:00Z
aux simulate --simulation.base=2026-01-15T12:00:00Z
aux power-off --simulation.at=2026-01-15T13:00:00Z
aux power-status
```

Para ritmo real, omitir las fechas. Ejecutar `aux power-on` y luego
`aux simulate --simulation.mode=continuous`. Desde otra consola con el mismo
entorno y la función `aux`, usar `aux power-status` y `aux power-off`.

| Comando | Efecto |
| --- | --- |
| `power-on` | Guarda el marcador de alimentación, el UUID, el ordinal y el inicio pendiente juntos. Repetirlo encendida conserva el ciclo. Puede quedar sin DATA. |
| `power-status` | Muestra el estado local de alimentación, la identidad y los límites del ciclo. `NONE` indica que todavía no se usaron ciclos. |
| `power-off` | Detiene la corrida, persiste el cierre e intenta entregarlo con prioridad aunque otro lote esté en vuelo. |
| `power-cut` | Interrumpe la corrida y marca el corte simulado sin guardar ni transmitir un evento de fin. El próximo encendido crea otra sesión. |
| `stop-simulation` | Finaliza la corrida y mantiene la alimentación. Se pueden generar varias corridas en la misma sesión. |

Los estados locales `ON`, `OFF` y `CUT` modelan la señal del simulador. La
plataforma determina el estado web. Reiniciar Java o un contenedor conserva
el marcador y los pendientes. Después del primer encendido, para generar
mediciones debe haber alimentación. Deshabilitar el transporte v2 conserva
los originales pendientes y no los convierte a v1.

En escenarios históricos especificar inicio, base y fin en UTC con `Z`.
La base de cada corrida debe ser igual o posterior al encendido. El cierre
explícito debe incluir la última muestra. Si se omite su instante, se usa
la hora actual o la última ocurrencia del ciclo si el escenario se adelantó.
Los eventos consumen secuencia de productor y quedan fuera de los contadores
de DATA de la corrida. El reenvío por corrida mantiene su alcance de DATA.

### Envío y recuperación

Los comandos de alimentación toman la configuración de argumentos `--clave=valor`,
propiedades JVM y variables de entorno. Usar los mismos valores que en el
servicio. Para el cierre, conservar la opción v2 activa y montar el secreto
también en la consola. El plazo `STATION_SESSIONS_SHUTDOWN_TIMEOUT` (5 s por
defecto) rige desde la entrada al comando Java e incluye la espera de SQLite,
la solicitud y la confirmación local. El arranque del contenedor queda fuera
de ese plazo. Ante un fallo de persistencia el comando informa el error.
Revisar el estado y el almacenamiento antes de suponer que se guardó el cierre.

Sin confirmación, el cierre queda pendiente. El servicio de sincronización
lo reintenta al volver a contar con alimentación y enlace, con el ID e
instante originales. Un rechazo explícito conserva el motivo para revisión.
El cierre prioritario no espera al bloqueo de los lotes ordinarios. Los
envíos ya iniciados pueden registrar su respuesta, sin iniciar nuevos lotes
con la máquina apagada.

Tras confirmar un inicio como `OPERATIONAL`, se emite un pulso autenticado.
El servicio lo repite mientras haya alimentación, incluso sin una corrida,
y genera otro al recuperar el enlace. Cada pulso reserva una secuencia y
usa la hora UTC del intercambio. No se encola ni reenvía. Configurar
`STATION_SESSIONS_ACTIVITY_INTERVAL` (5 min por defecto) por debajo de una
hora, dejando margen para las tolerancias del receptor. Estos valores son
parámetros del prototipo pendientes de validación física.

## Simulación de mediciones

Preparar la identidad y aplicar la configuración antes de generar. El generador
trabaja con la configuración guardada y sin credenciales ni conexión a la
plataforma. La corrida principal de la Instancia `000123` usa una base UTC
dentro de la vigencia del catálogo. Elegir otra base vigente si corresponde.

```sh
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps auxiliary \
  simulate --simulation.base=2026-01-15T12:00:00Z
```

El comando imprime el identificador de corrida y, al finalizar, el estado y
los contadores de lecturas y registros. La base se expresa en UTC con sufijo
`Z`. Si se omite, se usa la hora de inicio. La duración finita predeterminada
es `PT1H`. Se aceptan duraciones ISO 8601 positivas en segundos enteros.

| Opción | Comportamiento |
| --- | --- |
| `--simulation.mode=accelerated` | Reloj acelerado predeterminado, sin esperas reales. |
| `--simulation.mode=realtime` | Un segundo simulado por segundo real durante la duración indicada. |
| `--simulation.mode=continuous` | Ritmo real hasta la parada explícita, sin argumento de duración. |
| `--simulation.duration=PT10M` | Regresión rápida de diez minutos. También se admiten `PT8H`, `PT24H` o `P3D`. |
| `--simulation.scenario=/ruta/escenario.json` | Archivo alternativo accesible en el contenedor. Su contenido se guarda al iniciar. |

La hora principal incluye el instante inicial y excluye el final. Con la
configuración de demostración se leen 3.600 RPM y 1.800 temperaturas y se
guardan 60 pares DATA, desde el minuto 0 hasta el 59. La regresión produce
20 DATA. Si una lectura no coincide con el límite de registro se selecciona
la primera lectura que lo alcanza o supera, con su propia hora de ocurrencia.

### Señales y calidad

El [escenario incluido](../../station/auxiliary/src/main/resources/engine-scenario.json)
repite una hora de señales provisionales. Sus etapas representan arranque,
estabilización, trabajo, reducción de régimen y enfriamiento. Son entradas
de prueba sin diagnóstico de estado de máquina ni validación física.
Cada etapa tiene un nombre, duración entera positiva en segundos y dos
señales. Cada par numérico define una rampa lineal desde el valor inicial
hasta el límite final excluido. Se redondean RPM a unidades y temperatura a
centésimas de °C. Las marcas `MISSING` e `INVALID` conservan valor nulo.
El siguiente ejemplo alterna falta de señal y recuperación.

```json
{
  "stages": [
    {"name":"fault","seconds":60,"rpm":"MISSING","coolant":"INVALID"},
    {"name":"recovery","seconds":120,"rpm":[0,1200],"coolant":[30,45]}
  ]
}
```

### Ejecución continua y reinicio

Ejecutar en primer plano. Desde otra terminal se puede consultar o detener
la corrida activa con el mismo proyecto Compose y volumen.

```sh
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps auxiliary \
  simulate --simulation.mode=continuous
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps auxiliary simulation-status
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps auxiliary stop-simulation
```

Solo se permite una corrida `RUNNING` por base. `stop-simulation` deja
la corrida en `STOPPED`. Una ejecución finita terminada queda en `COMPLETED`.
Para consultar una corrida concreta agregar `--simulation.id=<id>` al
comando de estado. Cada nueva corrida recibe su propio identificador y
nuevos identificadores de registro, con continuidad de secuencia.

Si se interrumpe el proceso, el arranque del servicio recupera una corrida
continua aún activa. Para retomar manualmente una corrida interrumpida,
usar `resume-simulation` en lugar de `simulate`. No ejecutar dos procesos
de recuperación para la misma corrida. En modo acelerado se reconstruye el
avance desde el último punto confirmado. A ritmo real se omiten los instantes
sin observación y se mantiene la fase de las cadencias. El reloj del equipo
debe estar sincronizado. Una parada voluntaria requiere `stop-simulation`,
ya que interrumpir el proceso deja abierta la posibilidad de recuperación.

Una corrida conserva su versión aplicada. Si cambia durante el procesamiento,
la ejecución falla para evitar mezclar configuraciones. Tras resolver la
causa de un estado `FAILED`, iniciar una nueva corrida. Los originales
permanecen disponibles. Controlar el espacio libre del volumen en ejecución
continua, dado que se conservan los originales incluso después de confirmarlos.

## Envío y reenvío de mediciones

Usar la misma identidad con permiso `RECORDS_WRITE` y el archivo de secreto
indicado en la preparación de la configuración. Para operar sobre una corrida,
asignar a `RUN_ID` el valor de `runId` informado por la simulación.

```sh
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps \
  -v "${STATION_SECRET_PATH:?}:/run/secrets/station_token:ro" auxiliary send-pending
docker compose -f infrastructure/auxiliary/compose.yaml run --rm --no-deps \
  -v "${STATION_SECRET_PATH:?}:/run/secrets/station_token:ro" auxiliary \
  resend-run --simulation.id="${RUN_ID:?}"
```

- `send-pending` recorre los pendientes por secuencia. Para limitarlo a una
  corrida, agregar `--simulation.id="${RUN_ID:?}"`.
- `resend-run` requiere la corrida y vuelve a transmitir todos sus originales,
  incluidos los confirmados y rechazados. Conserva el contenido persistido,
  aunque haya cambiado la configuración vigente.
- Cada ejecución toma la última secuencia al comenzar. La simulación puede
  continuar mientras se envían lotes. Las mediciones posteriores quedan para
  el próximo comando o ciclo automático.

La solicitud a `POST /integration/v1/records` admite por defecto 100 registros
y 65 536 bytes de JSON UTF-8, incluidos los separadores y la envoltura.
Ajustar `--station.records.max-records` y `--station.records.max-bytes` a
los límites de ingesta. Ante HTTP 413 se divide el lote. Si un original
excede el límite por sí solo, el comando se detiene e identifica el registro.

Por defecto se realizan hasta tres intentos con esperas de uno y dos segundos.
Se pueden ajustar con `--station.records.attempts=3` (1 a 10) y
`--station.records.retry-delay=1s` (positiva). La espera se duplica hasta
el tope de `--station.records.max-retry-delay=30s`. Se reintentan los errores de transporte, HTTP 429 y 5xx.
Los errores de autorización detienen el envío. Tras corregir la causa,
repetir `send-pending`. Las confirmaciones anteriores permanecen en SQLite.

En una respuesta parcial se reintentan solo los identificadores sin respuesta
válida y los marcados `RETRY`. Las respuestas duplicadas para un identificador
son ambiguas y las ajenas al lote se ignoran. El resumen informa confirmados
(`confirmed`), rechazados (`rejected`) y sin confirmación definitiva
(`unanswered`) de esa ejecución. El comando termina con error si quedó alguno
sin resolver, hubo rechazos o se interrumpió el intercambio. Consultar
`delivery_result` por `record_id` y `attempt` para ver clase y motivo.

## Recuperación y persistencia

Al arrancar, el auxiliar exige el archivo existente, valida la versión del
esquema (`user_version = 2`), la identidad, las claves foráneas y la
coherencia entre registros, secuencia y posiciones. Un error detiene el
arranque sin borrar ni reemplazar los datos. La migración desde la versión 1
agrega el progreso de simulación en una transacción. Las corridas anteriores
conservan sus originales sin inferir qué ejecución estaba activa.
La salud local es independiente
de la conectividad con la plataforma.

El almacenamiento local usa SQLite JDBC con claves foráneas habilitadas,
`synchronous=FULL` y una espera máxima de 5 s ante bloqueos de SQLite.
Conserva el diario predeterminado de las bases nuevas. Cada escritura toma
el bloqueo con `BEGIN IMMEDIATE` antes de consultar y actualizar el estado.
Las operaciones de red quedan fuera de la transacción.

- Una configuración aplicada y su informe pendiente se guardan juntos.
  Un rechazo conserva la versión anterior y el motivo.
- La corrida guarda el escenario JSON, el instante base UTC y la posición
  del próximo registro. La secuencia es del productor y continúa entre
  corridas. Cada original conserva el valor, la calidad, la unidad, el
  instante y la versión aplicada. Su inserción lo deja pendiente y avanza
  ambos contadores en la misma transacción.
- `ACCEPTED` y `ALREADY_STORED` confirman el registro. `RETRY` conserva el
  pendiente y `REJECTED` queda separado para revisión. Los resultados de
  cada intento se conservan sin alterar la medición original.

Las mediciones seleccionadas en el mismo instante y su avance temporal
se confirman en una sola transacción. El arranque no crea corridas nuevas.
Con sincronización habilitada se retoma el envío de pendientes.

Para ejecutar las pruebas aisladas con archivos temporales y procesos Java
independientes, usar `./mvnw -pl station/auxiliary -am verify` desde la raíz.

Para comprobar el intercambio con Gateway, Gestión y PostgreSQL, usar Java 25,
Docker y Python 3 en Linux o WSL. La prueba crea una base temporal, ejecuta
los JAR en puertos locales y descarta una confirmación después del guardado
central. También comprueba rechazo, recuperación y revocación. No requiere
levantar Compose ni usa sus volúmenes.

```sh
./mvnw -pl backend/management,infrastructure/api-gateway,station/auxiliary -am package
python3 infrastructure/auxiliary/test_configuration.py
```

Para incluir Registros y MongoDB temporales, la prueba con `--records`
interrumpe la respuesta del segundo lote, recupera los pendientes, reenvía
la corrida y compara el contenido y la primera recepción ante un conflicto.

```sh
./mvnw -pl backend/management,backend/records,infrastructure/api-gateway,station/auxiliary -am package
python3 infrastructure/auxiliary/test_configuration.py --records
```
