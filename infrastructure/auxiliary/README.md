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
La comprobación de salud consulta el archivo sin crearlo.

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

## Arranque y diagnóstico

Ejecutar desde la raíz del repositorio, con Docker en ejecución.
El proyecto auxiliar se puede iniciar de forma independiente.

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

## Recuperación y persistencia

Al arrancar, el auxiliar exige el archivo existente, valida la versión del
esquema (`user_version = 1`), la identidad, las claves foráneas y la
coherencia entre registros, secuencia y posiciones. Un error detiene el
arranque sin borrar ni reemplazar los datos. La salud local es independiente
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

Reabrir el almacenamiento recupera el punto confirmado. El arranque por sí
solo todavía no genera muestras ni reenvía pendientes. El auxiliar no
reconstruye lecturas del período en que estuvo detenido.

Para ejecutar las pruebas aisladas con archivos temporales y procesos Java
independientes, usar `./mvnw -pl station/auxiliary -am verify` desde la raíz.
