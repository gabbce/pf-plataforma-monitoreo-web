# Cobertura y evidencia del Prototipo 1

La numeración sigue los 20 criterios de la [ficha P1][p1]. Para repetir una
comprobación, buscar el criterio, abrir el código y la prueba indicados y
usar el [guion de demostración][guion]. La [matriz de trazabilidad][traza]
y los [escenarios EV/PT][ev] definen el alcance de cada referencia.

## Cómo leer la evidencia

- **Implementación.** Los enlaces de la segunda columna señalan dónde revisar
  la regla y sus condiciones. Para los ciclos, contrastar también el
  [contrato v2][v2] y las [operaciones web][api].
- **Comprobación parcial.** Los recorridos **conectados** usan Station,
  SQLite, NGINX, Gateway, Gestión, PostgreSQL, Registros y MongoDB locales.
  La adquisición siempre es [simulada][sim]. Los casos **controlados** aíslan
  relojes, respuestas, fallos de escritura o interacciones en Chromium.
  Una captura documenta un estado visible. Los cambios en el tiempo se
  comprueban con los verificadores.
- **Revisión con el responsable.** [#58][revision] documenta las observaciones
  y los ajustes aprobados. [#59][cierre] consolida la evidencia para la
  revisión final de P1. Las pruebas finales PT-01 y PT-04 quedan fuera.
  Las [referencias de diseño][diseno] y el [cierre visual en Figma][figma]
  sirven para comparar la interfaz. La consulta a la empresa y la validación
  física son independientes de esta evidencia.

## Referencias y límites de P1

| Área | Requisitos, casos de uso y reglas | Alcance de la comprobación |
|---|---|---|
| Variables | RF-01/02/03/07 · soporte a CU-01/02 · RNF-03/07 · RN-03 | EV-01 parcial. Identidad, normalización y contexto de RPM y temperatura. Se excluyen la adquisición física y las funciones F1–F7 completas. |
| Entrega | RF-09 y, para persistencia local del ciclo, RF-08 parciales · RNF-03/04/07 | EV-03 parcial. Cola, cierre prioritario y reenvío. Quedan fuera la continuidad local integral, el respaldo independiente y la recuperación ante pérdida del almacenamiento. |
| Ficha | RF-11 y CU-01 parciales · RNF-02/03/08 · RN-03 | EV-01 y PT-03 parciales. Lecturas, tendencias y contacto. Los estados describen la sesión de alimentación. Se excluyen diagnóstico, alertas y horas productivas. |
| Histórico | RF-12 y CU-02 parciales · RNF-02/03/08 · RN-03 | EV-05 parcial. Recuperación por sesión y contexto de ocurrencia. Falta reconstruir el caso completo con estados, eventos, alertas y observaciones. |
| Acceso | RF-16 para las operaciones incluidas · CU-01/02 · RNF-04 · RN-01 | EV-06 parcial. Autorización, sesión web y revocación. Se excluye la administración completa. |
| Preparación | Soporte a RF-17/18/19/20 y CU-05/06/07 · RNF-03/04/06 · RN-02/05 | EV-07 parcial. Aprovisionamiento, primera configuración y resultado de aplicación. Queda pendiente el ciclo completo de actualización remota. |
| Catálogo | RNF-07 | Base para PT-02. Revisar la separación entre [catálogo][catalogo], [escenario][sim], [procesamiento][proc] y contratos. Cambiar la fuente de una variable existente no demuestra el costo de incorporar otra variable o un adaptador nuevo. |

## Matriz por criterio

### Identidad, conservación y contexto

| N.º | Implementación y área | Escenario y comprobación reproducible |
|---|---|---|
| 01 | Chasis textual · Variables, Preparación, Acceso. [Catálogo de máquinas][maquinas] y [consultas][consultas]. | **Conectado** · [Preparación][prep] y [corrida principal][principal]. Seguir `000123` desde SQLite y PostgreSQL hasta los originales de MongoDB, la API y el [listado autorizado][img-maquinas]. Conservar los ceros iniciales. |
| 02 | Dos variables · Variables, Ficha, Histórico, Catálogo. [Procesamiento][proc] y [persistencia local][local]. | **Conectado** · [Corrida principal][principal] y [navegador][web]. Contrastar una hora del [escenario][sim] con SQLite, MongoDB, API, gráfico, tabla y detalles. Son 60 DATA por variable, más inicio y cierre. Verificar valor, unidad, calidad, ocurrencia y recepción. [Diez minutos y modo continuo][modos] cubren por separado 20 DATA, ritmo real, reinicio y parada. |
| 03 | Confirmación y pendientes · Entrega. [Ingesta][ingesta], [almacenamiento][durable] y [sincronización][sync]. | **Conectado** · [Corte de enlace][vivo] durante adquisición y [reinicio sin corrida][rec] con los mismos IDs. **Controlado** · [MongoDB][mongo] y [respuesta de ingesta][respuesta] ante escritura incierta deben exigir reintento sin `ACCEPTED`. [Emisor][envios] verifica exclusión manual/automática, límites, reintentos y altas durante el envío. |
| 04 | Idempotencia · Entrega. [Originales][durable]. | **Conectado** · [Reenvío por lotes][principal] con `ALREADY_STORED`, misma cantidad, contenido y primera recepción. [Conflicto][rec] con ID repetido y contenido distinto debe rechazarse. **Controlado** · [Inserciones concurrentes y confirmación ambigua][mongo]. |
| 05 | Persistencia central · Entrega, Preparación. [Volúmenes centrales][compose]. | **Conectado** · [Recreación central][principal]. Verificar contenedores nuevos con los mismos volúmenes, catálogo, permisos, configuración, originales e histórico por API y web. [El recorrido de sesiones][vivo] solo recrea Registros en la parte central. |
| 06 | Tardíos · Variables, Entrega, Histórico. [Resolución de fuente][fuente] y [última lectura][lectura]. | **Conectado** · [Cruce de medianoche][rec] con recepción desordenada. Resolver `rpm-b` antes del cambio y `rpm-c` desde las 00:00 de Argentina. La última lectura se elige por ocurrencia. Comparar el corte congelado y el nuevo. |
| 07 | Contexto histórico · Variables, Histórico, Catálogo. [Contexto de ingesta][contexto] y [lectura almacenada][durable]. | **Controlado** · [Vigencias][vigencias] y [originales equivalentes][mongo]. Tras cambiar el catálogo, comparar ID, valor, unidad y fuente originales al releer y reenviar. **Conectado** · [Recuperación][rec] con temperatura como referencia sin cambio de fuente. |
| 08 | Configuración aplicada · Preparación, Entrega. [Servicio de configuración][gestionconfig] y [aplicación local][config]. | **Conectado** · [Preparación repetida][prep] con un único informe `APPLIED` y [recuperación][rec] tras cambiar la configuración. Contrastar la versión guardada en SQLite con cada DATA y la API. **Controlado** · [Reenvío tras cambio][envios]. La versión aplicable es la usada al generar cada registro. |

### Ciclos y consultas

| N.º | Implementación y área | Escenario y comprobación reproducible |
|---|---|---|
| 09 | Identidad del ciclo · Entrega, Preparación, Histórico. [Ciclos locales][ciclos] y [reconciliación][estado]. | **Conectado** · [Reinicio][rec] y [ciclo vacío][vivo]. Un productor por Instancia conserva UUID y secuencia ante reinicio de proceso o desconexión. Un encendido nuevo cambia ambos. **Controlado** · [Almacenamiento local][pruebaciclos] y [aislamiento en Registros][mongo] separan inicio, DATA y cierre v2 de los v1 sin asociación inferida. |
| 10 | Apagado ordenado · Entrega. [Secuencia de apagado][apagado] y [envío][emisor]. | **Conectado** · [Cierre con enlace][principal] y [sin enlace][vivo]. **Controlado** · [Prioridad, contención y respuesta perdida][entrega]. Detener adquisición y envíos ordinarios, guardar el cierre pendiente antes de intentar enviarlo, acotar la espera y recuperar el mismo ID e instante al volver la alimentación y la conectividad. El corte abrupto puede omitir el aviso. El margen de alimentación física y F1–F7 completas quedan fuera. |
| 11 | Actividad · Entrega, Ficha, Acceso. [Señal sin cola][pulso] y [estado al corte][estado]. | **Controlado** · [Station][entrega] y [Registros][mongo] a los 3599, 3600 y 3601 s. Al alcanzar 60 min configurables pasa a «Finalización sin confirmar». Solo actividad autenticada, fresca y con secuencia nueva del mismo ciclo devuelve «En curso». Excluir duplicados, DATA tardíos, otros contactos y reenvío de pulsos. El silencio no prueba apagado. |
| 12 | Cierre y corte común · Entrega, Ficha, Histórico, Acceso. [Estado][estado], [lecturas][consultas] y [cinco operaciones][controlador]. | **Conectado** · [Ciclos sucesivos][vivo] y [consulta histórica][web]. **Controlado** · [Reconciliación][mongo] y [autorización por página][pruebaapi]. Un sucesor finaliza el ciclo anterior en su última ocurrencia conocida. Si solo hay inicio, queda duración indeterminada. Un tardío ajusta el límite y el cierre explícito consistente prevalece sin reabrir ni desplazar ciclos. Contrastar «Finalizada» sin calificadores en [la web][ui]. Verificar intersección de fechas, límites desconocidos, vacío, mismo `asOf` en las cinco consultas e inclusión de la última o única muestra al pedir la sesión completa. |
| 13 | Calidad y actualización · Ficha, Histórico. [Resumen][resumen], [detalle][detalle] y [actualización][refresco]. | **Conectado** · [Ficha abierta][live] durante pérdida y recuperación del enlace. Seguir ambas variables, tendencias, contacto y antigüedad sin recarga. Conservar filtros y resultados históricos. **Controlado** · [Registros][mongo], [temporización][temporizador] y [navegador][ui]. Excluir `REVIEW`, distinguir cero válido, ausencia e invalidez. Ante errores transitorios conservar datos y advertir. Evitar solapamientos y retrocesos. Detener consultas al salir o perder autorización. Aplicar las reglas por estado que siguen. |
| 14 | Autorización · Acceso, Preparación. [Credenciales técnicas][cred] y [acceso web][auth]. | **Conectado** · [Revocación entre páginas][vivo] con retiro de los datos visibles. **Controlado** · [Sesión y permisos][pruebaauth], [credenciales][pruebacred] y [controlador][pruebaapi]. Denegar sesión ausente o vencida, rol o asociación insuficientes y credenciales inválidas, revocadas o ajenas a la Instancia o productor. |

**Lectura del criterio 13.** El contacto autenticado corresponde a la máquina.
La antigüedad se calcula desde la medición. En curso se muestra en resumen
y detalle, y la vigencia por variable aparece en el resumen. Al alcanzar su
umbral pasa a desactualizada. Sin regla o con ocurrencia futura queda
indeterminada. Con finalización sin confirmar solo se muestra la antigüedad
en el resumen. Una sesión finalizada omite vigencia y antigüedad.
Los umbrales de 15 y 20 s del [escenario conectado][vivo] son provisionales
e independientes del vencimiento de actividad del criterio 11.

### Interacción y acceso web

| N.º | Implementación y área | Escenario y comprobación reproducible |
|---|---|---|
| 15 | Integridad visual · Ficha, Histórico. [Selección][workspace], [histórico][historial] y [gráfico][grafico]. | **Conectado** · [Hora completa][principal] y [consulta filtrada][web]. Comparar IDs, valores, unidades, calidad, última muestra, total y páginas bajo el mismo corte y sesión. [Ficha abierta][live] conserva la selección manual al iniciar otro ciclo. **Controlado** · [Series][series], [sesiones][pruebasesiones] y [navegador][ui]. Comprobar muestra única, huecos sin unir, fin exclusivo, sesión vacía, ausencia de sesión y error. |
| 16 | Selección de muestras · Ficha, Histórico. [Puntos][puntos] y [detalle][detalle]. | **Controlado** · [Chromium][ui] con puntos densos y coincidentes. Recorrer el eje X, comprobar guía y cuadro opaco con instante, valor, unidad y calidad. El clic debe abrir el punto resaltado. Recorrer coincidencias con teclado y controles táctiles. **Conectado** · [Correspondencia entre punto, fila y panel][web]. |
| 17 | Ampliación y lectura · Ficha, Histórico. [Gestos][gestos], [ventana][ventana] y [tabla][tabla]. | **Controlado** · [Intervalos][zoom] y [Chromium][ui]. Arrastrar y usar pinza sin abrir el detalle. Ampliar y restablecer por gráfico con período y corte comunes. Comprobar ejes, leyendas, selección y ampliación tras refrescar. Abrir la tabla compacta inicialmente plegada, activar filas, consultar y paginar sin perder foco ni posición. La emulación táctil cubre los gestos en Chromium. |
| 18 | Vigencia web · Acceso. [Sesiones][sesionesweb] y [actividad web][sesioncliente]. | **Controlado** · [Gestión][pruebaauth] y [navegador][ui]. Vencimiento efectivo al primero de 4 h de inactividad y 12 h absolutas. Renovación por interacción o cada 5 min en primer plano visible. Aviso 5 min antes si requiere ingreso manual. El sondeo y el segundo plano no renuevan ni restauran el acceso. |
| 19 | Recordarme · Acceso. [Ingreso][ingreso], [credencial persistente][sesionesweb] y [restauración][sesioncliente]. | **Conectado** · [Reabrir Chromium][reapertura] con el mismo perfil tras cerrar el proceso. Exigir ingreso sin persistencia, recuperar la ficha con «Recordarme» y volver a exigir ingreso tras salir explícitamente. **Controlado** · [Gestión][pruebaauth], [cliente][pruebacliente] y [pestañas][ui]. Rotación con límite fijo de 30 días desde la autenticación original. Revalidar identidad y permisos, cortar reintentos ante denegación y revocar al salir incluso con sesión vencida y varias pestañas. |
| 20 | Adaptación y respuesta · Ficha, Histórico, Acceso. [Ingreso][ingreso], [vistas][vistas] y [consulta][historial]. | **Controlado** · [Chromium][ui] comprueba centrado bajo la cabecera, márgenes de navegación y agrupación del título y descripción en máquinas y mediciones. **Conectado** · [Recorrido][web] a 1366, 768 y 360 px. Contrastar las [capturas](#capturas-conectadas), la [medición](#respuesta-de-la-consulta-histórica) y la [revisión con el responsable][revision]. |

## Capturas conectadas

Imágenes de la aplicación local en Chromium con datos ficticios. La base
funcional es [9796b4c][base]. Los anchos están expresados en píxeles CSS,
con ventana de 820 px de alto. Las páginas completas incluyen lo que se ve
al desplazarse. Los campos nativos de fecha siguen la configuración del
navegador. El escenario fija la ocurrencia, mientras que el contacto y la
recepción dependen del reloj de la ejecución.

| Momento | Qué observar |
|---|---|
| [Ingreso vacío][img-ingreso] y [máquinas][img-maquinas] | Centrado, opción de persistencia desmarcada y chasis textual. |
| [Listado de sesiones][img-sesiones] y [ficha anterior][img-ficha] | Separación de ciclos, duración y dos series. El cero de RPM es una lectura válida. |
| [Intervalo a 1366 px][img-intervalo], [768 px][img-tablet] y [360 px][img-movil] | Temperatura entre 09:10 y 09:30, hora argentina, con fin exclusivo. Las 20 filas son un recorte de la corrida de una hora. |
| [Detalle táctil a 360 px][img-detalle] | Ventana visible del panel. Contrastar la muestra de las 09:20 con la fila y el gráfico. |
| [Ficha sin enlace del emisor][img-corte] | Ventana visible en la simulación continua independiente. Lecturas válidas y desactualizadas durante un ciclo en curso. |

### Regeneración opcional

Usar los [requisitos de la prueba integrada][requisitos] y un puerto y una
red libres. Desde la raíz, en Bash, generar las imágenes en un directorio
temporal nuevo. Los proyectos de prueba se limpian al salir. El directorio
de imágenes se conserva para revisión.

```bash
mkdir -p .runtime
capturas=$(mktemp -d .runtime/p1-XXXXXX) &&
  PFC_P1_CAPTURE_DIR="$capturas" PFC_TEST_PORT=18157 PFC_TEST_SUBNET=10.251.157.0/24 \
  python3 -B infrastructure/auxiliary/test_work_sessions.py
```

Sin `PFC_P1_CAPTURE_DIR` se omite la exportación. El [capturador][captura]
comprueba que los campos de ingreso estén vacíos, evita mostrar la cuenta
de prueba y rechaza sobrescrituras. Revisar visualmente cada archivo antes
de compartirlo. Excluir credenciales, cabeceras, cookies y archivos del entorno.

## Respuesta de la consulta histórica

Para el criterio 20, usar el [recorrido conectado][vivo] y su [cronómetro
en Chromium][web]. Una cuenta de Servicio Técnico, página ya cargada,
una máquina, una sesión de 120 DATA, sin otros usuarios simulados. Medir
a 1366 px antes de iniciar la adquisición continua.

1. Alternar temperatura, RPM, temperatura, RPM y temperatura con el mismo
   `asOf`. Iniciar cada medición en el evento de clic sobre «Consultar».
2. Esperar la respuesta y el cambio de la serie de 60 puntos y de la
   primera página de 20 filas. El verificador distingue la serie por el
   ID final y la tabla por la unidad de su primera fila.
3. Terminar tras dos `requestAnimationFrame`, que dan al navegador una
   oportunidad de pintar. Quedan fuera el ingreso, la elección de variable,
   las comparaciones posteriores y la toma de capturas.
4. Informar en la conversación las cinco duraciones en orden, la mediana
   y el máximo en milisegundos. Contrastar cada una con los **2 s**
   provisionales e identificar la revisión y las condiciones de ejecución.

El intervalo de sondeo de la ficha (`VITE_SESSION_REFRESH_MS`, 3000 ms por
defecto en [Compose][compose]) regula cuándo pedir cambios. La respuesta a
«Consultar» mide otra operación. Ninguna de las dos cifras determina la
latencia desde la adquisición ni la capacidad bajo carga concurrente.

## Revisión conjunta y límites

El [registro de la revisión][observaciones] conserva el comportamiento
esperado y observado, la reproducción y el impacto. El [guion][repetir]
permite repetir los cuatro escenarios sin alterar la hora de referencia.

| Criterios relacionados | Qué revisar en la versión ajustada |
|---|---|
| 10–12 y 15 | El [aviso de fin][avisos] distingue un cierre de la pérdida de actualidad. «Finalización sin confirmar» conserva el fin vacío. Un cierre explícito y uno inferido se presentan igual. |
| 09, 12 y 15 | El [aviso de nuevo ciclo][avisos] sigue visible al consultar las tendencias. La ficha sigue automáticamente el ciclo o conserva la selección manual. Una nueva señal del mismo ciclo no anuncia un inicio. |
| 13, 15 y 16 | Las [cruces ámbar][puntos] distinguen muestras sin valor utilizable de los puntos rojos válidos. La línea se interrumpe y el detalle conserva la calidad. |
| 02 y 03 | La [comprobación de salud][salud] distingue el servicio HTTP del simulador en consola. El [recorrido continuo][vivo] verifica por separado el avance local durante el corte y la entrega posterior. |

La revisión corresponde al responsable del proyecto. La adquisición es
simulada y el entorno local usa HTTP. Para la [demo desplegada][tls] quedan
por verificar el certificado y la confianza de la entrada HTTPS y, por
separado, el protocolo, la identidad y la confianza del salto interno.

[p1]: https://docs.google.com/document/d/1HEcfnedONjGtWyyDrDRskmFqxkQ3vq_fDSl03aKEdiA/edit?tab=t.oa8mg6w5a8fu
[traza]: https://docs.google.com/document/d/1DhqE3VO6oTLWiWkDSnQxOZMqx_2QpAl2phJYV9dCLEU/edit
[ev]: https://docs.google.com/document/d/10MyDRSAXaBPo9lOtr39y4P6I29kgWWlSlyNNiDZDMLY/edit
[base]: https://github.com/gabbce/pf-plataforma-monitoreo-web/commit/9796b4cdb5705efd40074c256b8c09d34b6aa3e6
[revision]: https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/58
[observaciones]: https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/58#issuecomment-8261859404
[repetir]: guion-demostracion-p1.md#repetir-las-observaciones-de-la-revisión-conjunta
[avisos]: ../frontend/src/components/session-controls.tsx
[salud]: ../infrastructure/auxiliary/compose.yaml
[reapertura]: ../frontend/browser/access-restart-compose.ts
[cierre]: https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/59
[guion]: guion-demostracion-p1.md
[tls]: guion-demostracion-p1.md#despliegue-de-la-demo
[v2]: contratos/sesiones/README.md
[api]: contratos/web/openapi.yaml
[diseno]: diseno/interfaces-p1.md
[figma]: diseno/cierre-p1/cierre.md
[sim]: ../station/auxiliary/src/main/resources/engine-scenario.json
[compose]: ../infrastructure/platform/compose.yaml
[prep]: ../infrastructure/auxiliary/test_preparation.py
[principal]: ../infrastructure/auxiliary/test_main_run.py
[rec]: ../infrastructure/auxiliary/test_recovery.py
[modos]: ../infrastructure/auxiliary/test_compose.py
[vivo]: ../infrastructure/auxiliary/test_work_sessions.py
[requisitos]: ../infrastructure/auxiliary/README.md#aceptación-integrada-de-p1-06
[catalogo]: ../backend/management/src/main/java/ar/edu/utn/frsf/pfc/management/catalog/DemoFixtureLoader.java
[maquinas]: ../backend/management/src/main/java/ar/edu/utn/frsf/pfc/management/web/WebMachineCatalog.java
[fuente]: ../backend/management/src/main/java/ar/edu/utn/frsf/pfc/management/catalog/DataSourceResolver.java
[contexto]: ../backend/management/src/main/java/ar/edu/utn/frsf/pfc/management/catalog/DataContextController.java
[gestionconfig]: ../backend/management/src/main/java/ar/edu/utn/frsf/pfc/management/station/StationConfigurationService.java
[cred]: ../backend/management/src/main/java/ar/edu/utn/frsf/pfc/management/station/StationCredentials.java
[auth]: ../backend/management/src/main/java/ar/edu/utn/frsf/pfc/management/web/WebAccessController.java
[sesionesweb]: ../backend/management/src/main/java/ar/edu/utn/frsf/pfc/management/web/WebSessions.java
[vigencias]: ../backend/management/src/test/java/ar/edu/utn/frsf/pfc/management/DataSourceResolverIT.java
[pruebacred]: ../backend/management/src/test/java/ar/edu/utn/frsf/pfc/management/StationCredentialsIT.java
[pruebaauth]: ../backend/management/src/test/java/ar/edu/utn/frsf/pfc/management/ManagementWebAccessIT.java
[consultas]: ../backend/records/src/main/java/ar/edu/utn/frsf/pfc/records/storage/WorkSessionReads.java
[estado]: ../backend/records/src/main/java/ar/edu/utn/frsf/pfc/records/storage/WorkSessionStore.java
[lectura]: ../backend/records/src/main/java/ar/edu/utn/frsf/pfc/records/storage/MeasurementReads.java
[durable]: ../backend/records/src/main/java/ar/edu/utn/frsf/pfc/records/storage/StoredDataRecords.java
[ingesta]: ../backend/records/src/main/java/ar/edu/utn/frsf/pfc/records/ingestion/RecordsIngestion.java
[controlador]: ../backend/records/src/main/java/ar/edu/utn/frsf/pfc/records/web/WorkSessionsController.java
[mongo]: ../backend/records/src/test/java/ar/edu/utn/frsf/pfc/records/storage/StoredDataRecordsIT.java
[respuesta]: ../backend/records/src/test/java/ar/edu/utn/frsf/pfc/records/ingestion/RecordsIngestionControllerTests.java
[pruebaapi]: ../backend/records/src/test/java/ar/edu/utn/frsf/pfc/records/web/WorkSessionsControllerTests.java
[proc]: ../station/auxiliary/src/main/java/ar/edu/utn/frsf/pfc/station/auxiliary/MeasurementProcessor.java
[local]: ../station/auxiliary/src/main/java/ar/edu/utn/frsf/pfc/station/auxiliary/SimulationStore.java
[config]: ../station/auxiliary/src/main/java/ar/edu/utn/frsf/pfc/station/auxiliary/StationConfiguration.java
[sync]: ../station/auxiliary/src/main/java/ar/edu/utn/frsf/pfc/station/auxiliary/RecordSynchronization.java
[ciclos]: ../station/auxiliary/src/main/java/ar/edu/utn/frsf/pfc/station/auxiliary/WorkSessions.java
[apagado]: ../station/auxiliary/src/main/java/ar/edu/utn/frsf/pfc/station/auxiliary/PowerShutdown.java
[emisor]: ../station/auxiliary/src/main/java/ar/edu/utn/frsf/pfc/station/auxiliary/RecordSender.java
[pulso]: ../station/auxiliary/src/main/java/ar/edu/utn/frsf/pfc/station/auxiliary/ActivitySender.java
[envios]: ../station/auxiliary/src/test/java/ar/edu/utn/frsf/pfc/station/auxiliary/RecordSenderTests.java
[pruebaciclos]: ../station/auxiliary/src/test/java/ar/edu/utn/frsf/pfc/station/auxiliary/WorkSessionStorageTests.java
[entrega]: ../station/auxiliary/src/test/java/ar/edu/utn/frsf/pfc/station/auxiliary/WorkSessionDeliveryTests.java
[web]: ../frontend/browser/work-sessions-compose.ts
[live]: ../frontend/browser/live-sessions-compose.ts
[captura]: ../frontend/browser/capture.ts
[ui]: ../frontend/browser/management-readings.ts
[refresco]: ../frontend/src/use-session-refresh.ts
[sesioncliente]: ../frontend/src/use-web-access.ts
[ventana]: ../frontend/src/chart-window.ts
[vistas]: ../frontend/src/views
[ingreso]: ../frontend/src/views/access-view.tsx
[workspace]: ../frontend/src/views/machine-workspace.tsx
[historial]: ../frontend/src/views/session-measurements.tsx
[resumen]: ../frontend/src/components/reading-summary.tsx
[detalle]: ../frontend/src/components/reading-panel.tsx
[grafico]: ../frontend/src/components/measurement-chart.tsx
[puntos]: ../frontend/src/components/measurement-points.tsx
[gestos]: ../frontend/src/components/use-chart-gestures.ts
[tabla]: ../frontend/src/components/history-table.tsx
[temporizador]: ../frontend/test/session-refresh.test.ts
[pruebasesiones]: ../frontend/test/work-sessions.test.ts
[series]: ../frontend/test/history.test.ts
[zoom]: ../frontend/test/chart-window.test.ts
[pruebacliente]: ../frontend/test/web-access.test.ts
[img-ingreso]: evidencia-p1/ingreso-1366.png
[img-maquinas]: evidencia-p1/maquinas-1366.png
[img-sesiones]: evidencia-p1/sesiones-1366.png
[img-ficha]: evidencia-p1/ficha-1366.png
[img-intervalo]: evidencia-p1/intervalo-1366.png
[img-tablet]: evidencia-p1/historico-768.png
[img-movil]: evidencia-p1/historico-360.png
[img-detalle]: evidencia-p1/detalle-360.png
[img-corte]: evidencia-p1/sin-enlace-1366.png
