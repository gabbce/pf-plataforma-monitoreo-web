# Guion de demostración del Prototipo 1

El punto de partida es una Station configurada, sin ciclos ni mediciones.
La preparación automática comprueba que repetir la inicialización conserva
esa situación. Para recorrer la web a mano se usa un entorno aparte que
permanece disponible hasta que el operador lo detiene.

Para elegir qué recorrido repetir, consultar la [matriz de los 20 criterios
de P1](cobertura-p1.md). Incluye la generación opcional de capturas y el
método para medir la consulta histórica.

## Preparación automática

Ejecutar desde la raíz en Linux o WSL con Docker Desktop, contenedores Linux,
`host.docker.internal` accesible, Compose 2.24.4 o posterior (para
`!override`), Git, Python 3.10 o posterior y curl. La construcción requiere
acceso a las imágenes y dependencias. Las imágenes fijan Temurin 25,
Node.js 26.13.1, NGINX 1.30.7, PostgreSQL 19.0 y MongoDB 9.0.8.
Consultar las versiones y los digests en los [servicios centrales](../infrastructure/platform/compose.yaml),
la [imagen Java](../infrastructure/platform/java.Dockerfile) y el
[frontend](../frontend/Dockerfile).

Registrar el commit y cualquier diferencia local al informar la ejecución.
Elegir un puerto de loopback libre y una red privada /24 sin solapamientos.
El verificador divide esa red en cinco subredes /27.

```bash
git rev-parse HEAD
git status --short
docker compose version
PFC_TEST_PORT=18154 PFC_TEST_SUBNET=10.251.154.0/24 \
  python3 infrastructure/auxiliary/test_preparation.py
```

El [verificador](../infrastructure/auxiliary/test_preparation.py) utiliza
la [preparación compartida](../infrastructure/auxiliary/test_compose.py).
Crea dos proyectos Compose de nombre aleatorio, sustituye los secretos y
la publicación de NGINX y activa las sesiones v2. Al salir, limpia los
contenedores, redes, imágenes locales de los proyectos y volúmenes de
prueba, incluidos sus datos simulados. No reutiliza los recursos de la
demo ni deja una web abierta.

### Qué debe conservar la segunda inicialización

- **Gestión.** Repetir la carga del catálogo y las tres cuentas con los
  mismos datos, provisionar las mismas identidades y designar otra vez el
  productor. Se mantienen las cantidades de entidades y los registros de
  auditoría. La credencial vigente devuelve `ALREADY_EXISTS`. Solo
  `station-01` queda designado para emitir ciclos de `000123`. El segundo
  productor de prueba se reserva para los casos de autorización.
- **Station.** Volver a provisionar el mismo archivo SQLite con el mismo
  par chasis/productor. Conservar la identidad, la secuencia inicial y la
  versión aplicada. Volver a solicitar la configuración y comprobar que
  hay un único informe `APPLIED`, con el mismo identificador, versión y
  primera recepción en Gestión, confirmado localmente y sin pendientes.
- **Acceso.** Ingresar por NGINX con Servicio Técnico y consultar el chasis.
  La sesión más reciente debe ser nula. El verificador inspecciona las bases
  temporales desde el host. Station se comunica con la plataforma por la API.

## Referencia de la corrida principal

| Dato | Valor de prueba |
|---|---|
| Chasis textual y productor | `000123` y `station-01` |
| Período UTC | `[2026-01-15T12:00:00Z, 2026-01-15T13:00:00Z)` |
| Hora en Argentina | 15 de enero de 2026, de 09:00 a 10:00, fin exclusivo |
| RPM del motor | `engine.rpm`, fuente `rpm-b`, lectura cada 1 s |
| Temperatura del refrigerante | `engine.coolant_temperature`, fuente `coolant-a`, lectura cada 2 s |
| Registro de ambas variables | Cada 60 s, desde las 12:00 hasta las 12:59 UTC |
| Originales esperados | 60 DATA por variable y dos avisos de sesión por separado |

Los intervalos y las señales del [escenario](../station/auxiliary/src/main/resources/engine-scenario.json)
son provisionales. Gestión selecciona la configuración según el reloj del
servidor en el momento de la consulta. La asignación inicial comienza a
las 12:00 UTC del 15 de enero de 2026. La fecha del simulador no modifica
ese reloj.

### Verificar la corrida y la persistencia central

Preparar [Node y las dependencias del frontend](../frontend/README.md#requisitos)
e instalar Chromium. Ejecutar desde la raíz con un puerto y una red libres.
La prueba utiliza dos proyectos temporales propios y aplica la misma
limpieza que la preparación automática. Puede ejecutarse por separado.

```bash
npm --prefix frontend exec -- playwright install chromium
PFC_TEST_PORT=18155 PFC_TEST_SUBNET=10.251.155.0/24 \
  python3 infrastructure/auxiliary/test_main_run.py
```

El [verificador](../infrastructure/auxiliary/test_main_run.py) controla el
envío desde la consola con un máximo de 40 originales por lote. Compara las
mediciones con el escenario y SQLite. Comprueba en SQLite cada respuesta
`ACCEPTED` y, al reenviar los DATA aún con alimentación, cada
`ALREADY_STORED`. Contrasta en MongoDB el contenido, la fuente y la primera
recepción antes y después del reenvío. Tras el apagado deben quedar 122
originales en una sola sesión finalizada.

Con una cuenta de Servicio Técnico, compara las últimas mediciones y las
tres páginas de cada variable por la API. En Chromium recorre el catálogo,
la ficha y el histórico. Contrasta los puntos del gráfico, las filas y los
120 detalles, incluidos los instantes de medición y recepción. Abre
también desde el gráfico la primera muestra, una intermedia y la última
de cada variable. Las páginas y variables de cada consulta comparten corte.

Después de recrear el conjunto central, verifica que cambiaron los
contenedores y se conservaron los volúmenes, el catálogo, los permisos,
la configuración aplicada y los originales. Vuelve a autenticarse, repite
la consulta por API con el corte anterior y uno nuevo y recorre la web
con la referencia original.

Al final de esa misma prueba, el [recorrido de reapertura](../frontend/browser/access-restart-compose.ts)
inicia Chromium con dos perfiles temporales independientes. En cada caso
se autentica, cierra el navegador completo sin salir de la cuenta y lo
abre de nuevo con el mismo perfil, sin copiar cookies ni simular respuestas.

- Con «Recordarme» desmarcado, la restauración debe devolver 401 y la web
  debe pedir las credenciales sin mostrar el catálogo.
- Con «Recordarme» marcado, la restauración debe devolver 200 y permitir
  consultar la sesión finalizada de `000123`. Cerrar sesión desde la web y
  reabrir Chromium debe volver a exigir el ingreso.

Estos casos cubren un cierre normal con el perfil de prueba de Chromium.
La restauración de pestañas tras un fallo o por preferencias del navegador
puede conservar cookies de sesión. Los límites de vigencia y la revocación
en el servidor se comprueban por separado con reloj controlado.

Para comprobar qué ocurre cuando MongoDB no confirma la escritura, ejecutar
también las pruebas de Registros con Java 25 y Docker.

```bash
./mvnw -pl backend/records -am verify
```

`StoredDataRecordsIT` cubre la incertidumbre de escritura y la recuperación
con la primera recepción. `RecordsIngestionControllerTests` comprueba la
respuesta de reintento. La comparación posterior de los originales por sí
sola no acredita que el servicio haya esperado la confirmación durable.

## Recorrido manual conectado

### Preparar una copia aislada

Abrir una consola Bash nueva con OpenSSL y tar en la raíz del repositorio.
Ejecutar los bloques en orden en esa consola, sin traza de comandos.
Comprobar que estén libres el puerto `18156` y la red `10.251.156.0/24`.
Si hay conflictos, cambiar el puerto en NGINX, Station y el navegador
o elegir otra /24 privada y ajustar las cinco subredes /27 de los dos archivos.
Cada copia parte de la revisión confirmada, con su propio directorio de
secretos y nombres de proyecto únicos. Si se interrumpe la preparación, conservar el directorio,
los nombres y las credenciales para retomarla sobre los mismos volúmenes.

```bash
set -eo pipefail
stage=$(mktemp -d)
git archive HEAD | tar -x -C "$stage"
cd "$stage"
umask 077
./infrastructure/platform/prepare-local-config.sh
suffix=$(openssl rand -hex 6)
cat > .runtime/entrada.yaml <<'YAML'
services:
  nginx:
    ports: !override ["127.0.0.1:18156:80"]
networks:
  default: {ipam: {config: [{subnet: 10.251.156.0/27}]}}
  ingress: {ipam: {config: [{subnet: 10.251.156.32/27}]}}
  management-db: {ipam: {config: [{subnet: 10.251.156.64/27}]}}
  records-db: {ipam: {config: [{subnet: 10.251.156.96/27}]}}
YAML
cat > .runtime/auxiliar.yaml <<'YAML'
networks:
  default: {ipam: {config: [{subnet: 10.251.156.128/27}]}}
YAML
central=(docker compose -p "pfc-platform-$suffix" -f infrastructure/platform/compose.yaml -f "$stage/.runtime/entrada.yaml")
station=(docker compose -p "pfc-auxiliary-$suffix" -f infrastructure/auxiliary/compose.yaml -f "$stage/.runtime/auxiliar.yaml")
export STATION_PLATFORM_URL=http://host.docker.internal:18156
export STATION_SESSIONS_ENABLED=true STATION_INSTANCE_ID=000123 STATION_PRODUCER_ID=station-01
export STATION_SECRET_PATH="$stage/.runtime/station-token"
openssl rand -hex 32 > "$STATION_SECRET_PATH"
chmod 0444 "$STATION_SECRET_PATH"
"${central[@]}" up -d --build --wait
"${station[@]}" build auxiliary
```

Conservar las contraseñas elegidas en un gestor protegido. Introducirlas
sin mostrarlas. El token de Station se monta en solo lectura en el auxiliar
y se entrega por entrada estándar a Gestión. El directorio privado permite
que los contenedores lean sus archivos montados con el usuario de servicio.

```bash
read -rsp 'Servicio Técnico: ' PFC_DEMO_TECHNICIAN_PASSWORD; echo
read -rsp 'Propietario: ' PFC_DEMO_OWNER_PASSWORD; echo
read -rsp 'Propietario sin asociación: ' PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD; echo
management() { "${central[@]}" run --rm -T --no-deps management "$@"; }
aux() {
  "${station[@]}" run --rm -T --no-deps \
    -v "$STATION_SECRET_PATH:/run/secrets/station_token:ro" auxiliary "$@"
}
initialize_p1() {
  management load-demo-fixture
  export PFC_DEMO_TECHNICIAN_PASSWORD PFC_DEMO_OWNER_PASSWORD PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD
  "${central[@]}" run --rm -T --no-deps -e PFC_DEMO_TECHNICIAN_PASSWORD \
    -e PFC_DEMO_OWNER_PASSWORD -e PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD management load-demo-web-accounts
  export -n PFC_DEMO_TECHNICIAN_PASSWORD PFC_DEMO_OWNER_PASSWORD PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD
  management provision-station 000123 station-01 CONFIGURATION_READ CONFIGURATION_RESULTS_WRITE RECORDS_WRITE < "$STATION_SECRET_PATH"
  management assign-session-producer 000123 station-01
  aux provision-storage /var/lib/station/station.sqlite 000123 station-01
  aux prepare-configuration
  aux configuration-status
}
initialize_p1
initialize_p1
unset PFC_DEMO_TECHNICIAN_PASSWORD PFC_DEMO_OWNER_PASSWORD PFC_DEMO_UNASSOCIATED_OWNER_PASSWORD
"${station[@]}" up -d --wait
```

Comprobar que se conserva `appliedConfigVersion` con `pendingReports=0`.
Abrir [la web local](http://127.0.0.1:18156/) con `tecnico-ejemplo`.
La ficha de `000123` debe indicar que la máquina todavía no tiene sesiones.

### Hora de referencia y consulta

En esta corrida manual, controlar el envío por consola para contrastar los
lotes. Mantener la alimentación hasta terminar el reenvío. Guardar el
`runId` de la simulación, distinto del identificador de sesión de trabajo.

```bash
aux power-on --simulation.at=2026-01-15T12:00:00Z
aux simulate --simulation.base=2026-01-15T12:00:00Z --simulation.duration=PT1H
aux send-pending
```

1. Comprobar 3600 lecturas de RPM y 1800 de temperatura, con 120 DATA.
   El envío incluye también el inicio. En la ficha revisar las dos últimas
   mediciones y las tendencias. Comprobar la diferencia entre ocurrencia y
   recepción, especialmente al simular una fecha pasada.
2. Abrir **Ver historial**, buscar por el 15 de enero y entrar en la sesión.
   En cada variable desplegar la tabla, recorrer las tres páginas y comparar
   muestras iniciales, intermedias y finales con el gráfico y el detalle.
   Aplicar un intervalo interno y volver a la sesión completa. Para comparar
   todas las identidades, valores, unidades y calidad, usar el
   [verificador de la corrida principal](#verificar-la-corrida-y-la-persistencia-central)
   sobre sus propios datos.
3. Reenviar la corrida idéntica y apagar. El estado final de la sesión debe
   ser **Finalizada**. Contrastar los originales y su primera recepción
   con el corte anterior. El contador de confirmaciones incluye reenvíos,
   por lo que por sí solo no demuestra la ausencia de duplicados.

```bash
read -rp 'runId de la hora de referencia: ' RUN_ID
aux resend-run --simulation.id="${RUN_ID:?}"
aux power-off --simulation.at=2026-01-15T13:00:00Z
aux power-status
```

### Persistencia y escenarios separados

Conservar el proyecto central, la configuración
y los volúmenes `postgres_data`, `mongo_data` y `mongo_config`. Mantener
`sqlite_data` en el proyecto de Station. Con Station apagada, recrear el
conjunto central desde la misma consola.

```bash
"${central[@]}" up -d --wait --no-build --force-recreate
```

Sin ejecutar `initialize_p1`, regenerar ni reenviar datos, volver a ingresar
en una ventana privada y recorrer la misma sesión. Comprobar el intervalo,
las 60 mediciones por variable y sus primeras recepciones. La persistencia
en los volúmenes no demuestra la existencia de un respaldo independiente.

Para detener la copia manual conservando los volúmenes, ejecutar en la
misma consola y guardar la ruta y los nombres de ambos proyectos. No
compartir la carpeta privada, credenciales, cabeceras ni cookies en capturas.

```bash
"${station[@]}" stop
"${central[@]}" stop
printf 'Directorio %s\nProyectos pfc-platform-%s y pfc-auxiliary-%s\n' "$stage" "$suffix" "$suffix"
```

## Continuidad, reconciliación y casos excepcionales

Ejecutar desde la raíz de la copia de trabajo, en otra consola. Usar
los [requisitos del auxiliar](../infrastructure/auxiliary/README.md#aceptación-integrada-de-p1-06)
y reservar puertos y redes libres. Cada verificador crea y limpia sus
propios proyectos temporales. La corrida principal se mantiene aparte.

```bash
PFC_TEST_PORT=18160 PFC_TEST_SUBNET=10.251.160.0/24 python3 infrastructure/auxiliary/test_compose.py
PFC_TEST_PORT=18161 PFC_TEST_SUBNET=10.251.161.0/24 python3 infrastructure/auxiliary/test_work_sessions.py
PFC_TEST_PORT=18162 PFC_TEST_SUBNET=10.251.162.0/24 python3 infrastructure/auxiliary/test_recovery.py
```

| Recorrido conectado | Qué comprobar |
|---|---|
| [Modos de simulación](../infrastructure/auxiliary/README.md#aceptación-integrada-de-p1-05) | Diez minutos generan 20 DATA. El modo real respeta la duración configurada. El modo continuo retoma el avance tras reiniciar y permanece detenido tras una parada explícita. |
| [Ficha abierta en Chromium](../infrastructure/auxiliary/README.md#aceptación-integrada-de-p1-06) | Con la ficha abierta, iniciar la corrida continua por consola. Cortar solo el enlace del emisor. Aumentan los registros locales y la antigüedad, con calidad válida y la web disponible. La pérdida de vigencia no informa de una detención mecánica. Al reconectar, ambas variables se actualizan sin recarga ni envío manual y el histórico mantiene los filtros. |
| [Reinicio sin adquisición activa](../infrastructure/auxiliary/README.md#recuperación-sin-corrida-activa) | Comprobar la cola en SQLite, el mismo ciclo tras reiniciar, la primera recepción del reenvío y las fuentes a ambos lados de la medianoche. Contrastar el corte previo con el actualizado. |

### Repetir las observaciones de la revisión conjunta

Usar otra [copia aislada](#preparar-una-copia-aislada) y completar solo
la inicialización. Para abreviar la espera después de un corte abrupto,
se puede ejecutar este bloque **antes de iniciar esa copia**, en una
consola nueva dedicada a la prueba.

```bash
export STATION_SESSIONS_ACTIVITY_INTERVAL=PT5S
export PFC_SESSIONS_ACTIVITY_MAX_AGE=PT30S
export PFC_SESSIONS_INACTIVITY=PT1M
```

Así se envía actividad cada cinco segundos y se limita su antigüedad a
30 segundos para admitir el umbral de un minuto. Estos valores son de
prueba. Cerrar la consola después de detener la copia. La verificación
del límite normal de 60 minutos usa el reloj controlado de Registros.

Después de inicializar la copia, guardar el ejemplo
JSON de [señales y calidad](../infrastructure/auxiliary/README.md#señales-y-calidad)
en `.runtime/senales.json`, con permiso de lectura para el usuario del
contenedor. El archivo solo debe contener las etapas simuladas. En esa
misma consola habilitar el envío automático y lanzar la simulación.

```bash
sync=("${station[@]}" -f infrastructure/auxiliary/compose.sync.yaml)
"${sync[@]}" up -d --wait --no-build
start_cycle() {
  aux power-on
  "${station[@]}" run -d --rm --no-deps \
    -v "$stage/.runtime/senales.json:/app/senales.json:ro" \
    auxiliary simulate --simulation.mode=continuous --simulation.scenario=/app/senales.json
}
start_cycle
```

Mantener la ficha en primer plano y desplazarse hasta las tendencias.
Esperar a que se registren muestras de falla y recuperación antes del
apagado. Con la configuración de referencia se conserva un par por minuto.

1. Apagar Station con `aux power-off` y enlace disponible. Buscar el aviso «Sesión
   finalizada» con el instante del cierre. Debe desaparecer a los ocho
   segundos sin capturar el foco ni impedir la interacción con el gráfico.
2. Ejecutar `start_cycle`. Comprobar el aviso «Nueva sesión de trabajo» y el
   cambio automático. Repetir con una selección histórica manual. El aviso
   debe aparecer una sola vez y la selección debe conservarse.
3. Revisar el tramo de falla de sensor. La cruz y su resaltado deben verse en
   ámbar oscuro. Contrastar con los puntos rojos válidos, incluido el cero.
   No debe haber línea entre los dos extremos de la interrupción.
4. Comprobar la salud de ambos contenedores con `"${station[@]}" ps --all`.
   Contrastar dos lecturas de `aux simulation-status` separadas por un intervalo de
   adquisición. La comprobación del proceso y del archivo SQLite por sí
   sola no garantiza que avance la corrida ni que se entreguen los datos.

Con la sesión actual en curso, ejecutar `aux power-cut` y esperar al
vencimiento de la última señal vigente (60 min por defecto).
Comprobar «Finalización sin confirmar» sin hora de fin ni aviso de cierre.
Ejecutar `start_cycle` y revisar en el histórico la última ocurrencia del ciclo
anterior, incluidas las mediciones pendientes que lleguen al reconectar.
El fin debe presentarse igual que en un apagado ordenado. El tiempo de
alimentación no equivale a tiempo productivo. Terminar con `aux power-off`
y detener la copia como se indica en [Persistencia](#persistencia-y-escenarios-separados).

### Límites con reloj o respuestas controladas

Con Java 25, Docker, Node, las dependencias del frontend y del contrato
instaladas y Chromium disponible, ejecutar desde la raíz.

```bash
make test
make test-web
```

- **Station.** En `WorkSessionDeliveryTests`, contrastar la prioridad del
  cierre con envíos en curso, la falta de enlace y la respuesta perdida.
  El siguiente encendido reenvía el mismo cierre pendiente. Un corte abrupto
  deja el ciclo sin un aviso de apagado.
- **Sesiones.** En `StoredDataRecordsIT`, comprobar el estado a los 3599,
  3600 y 3601 segundos desde la última actividad fresca. Solo la actividad
  autenticada, vigente y de secuencia nueva del mismo ciclo puede devolverlo
  a En curso. Un ciclo posterior finaliza el anterior incluso antes del
  umbral. Los tardíos y el cierre explícito corrigen su límite sin reabrirlo
  ni cambiar consultas anteriores. Contrastar también sesión vacía y muestra
  única.
- **Mediciones.** Comprobar reintento ante escritura incierta y separación
  entre calidad, contacto y vigencia por variable. La vigencia se calcula
  desde la ocurrencia y cambia al alcanzar el umbral. Sin regla o ante una
  ocurrencia futura queda indeterminada.
- **Acceso.** En `ManagementWebAccessIT`, contrastar antes, al cumplir y
  después de las 4 h de inactividad, 12 h desde el ingreso y 30 días fijos
  con «Recordarme». Verificar rotación concurrente y revocación. En
  [Chromium con respuestas controladas](guia-frontend.md#verificar-los-recorridos),
  comprobar el aviso de cinco minutos, la renovación por interacción o en
  primer plano, la reapertura con y sin persistencia, el cierre y la
  denegación en dos pestañas. El sondeo no renueva la sesión. Un error
  transitorio conserva el último resultado autorizado con advertencia.
  Una denegación retira los datos y una respuesta tardía no los restituye.

## Despliegue de la demo

El HTTP de loopback y el acceso desde Docker Desktop solo cubren desarrollo
local. Antes de conectar una Station externa, preparar el nombre público de
la entrada HTTPS, un certificado vigente para ese nombre, su cadena de
confianza y la clave privada protegida en el punto de terminación TLS.
Configurar el origen HTTPS en Station y comprobar la confianza desde su
cliente y desde el navegador sin omitir la validación del certificado.
Mantener privados Gateway, los servicios y las bases.

Identificar dónde termina TLS y el destino del siguiente salto interno.
Durante el despliegue comprobar por separado el protocolo realmente
negociado en ese tramo, la identidad del destino y la confianza en la cadena.
Conservar evidencia saneada de ambos tramos. La entrada HTTPS por sí sola
no acredita el cifrado interno. Si el tramo interno usa HTTP o no puede
comprobarse, dejarlo señalado en la revisión del despliegue.
