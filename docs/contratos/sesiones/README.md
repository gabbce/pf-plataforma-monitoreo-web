# Sesiones de trabajo de P1

[Contrato de P1-06.3](https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/47)
para Station y emulador. El auxiliar implementa la [operación local por
ciclos](../../../infrastructure/auxiliary/README.md#ciclos-de-alimentación-y-sesiones-de-trabajo)
de #48. La [ingesta y reconciliación](../../../infrastructure/platform/README.md#sesiones-de-trabajo)
de #49 admite DATA v1 y v2, eventos de ciclo y actividad. Designar el
productor en Gestión antes de activar v2 en Station. Los originales v1
conservan su formato y se reenvían sin asociarlos por fecha. La
[consulta web por sesión](../../../infrastructure/platform/README.md#consulta-autorizada-por-sesión)
de #50 utiliza el mismo corte de visibilidad para estados y mediciones.

## Identidad y recuperación

Cada ciclo de alimentación pertenece a una Instancia, identificada por su
chasis literal. P1 designa **un productor de ciclos por Instancia**. Gestión
comprueba la credencial técnica vigente, el productor y su alcance en cada
envío. Renovar la credencial conserva el productor. Cambiar de productor o
perder el contador requiere resolver la continuidad antes de emitir ciclos.
Los contadores de productores distintos no se comparan.

- Un adaptador proporciona un marcador estable durante el encendido, ajeno
  al proceso, a la corrida y a la sesión web. El simulador conserva el marcador
  fuera del proceso y distingue encendido, apagado ordenado y corte abrupto.
  Si la señal es indeterminada, informar el problema y suspender la generación
  de originales vinculados hasta resolverlo.
- Al cambiar el marcador, guardar juntos en SQLite el marcador, un UUID
  `workSessionId`, el siguiente entero positivo `sessionSequence` del productor
  en esa Instancia y el inicio pendiente. Serializar esta operación antes de
  adquirir datos. Con el mismo marcador, recuperar identidad y contadores
  incluso tras reiniciar el software. Un ciclo ya cerrado requiere otro
  encendido para volver a adquirir.
- Cada original conserva su propio `recordId`, la `sequence` creciente del
  productor, la identidad de ciclo y su ocurrencia UTC. Insertarlo junto con
  su condición de pendiente. Un corte abrupto puede impedir el aviso.
  El próximo encendido preserva los pendientes sin fabricar el cierre.
- En el apagado ordenado, detener adquisición, F1–F7, pulsos y nuevos envíos
  ordinarios. Persistir una sola vez el cierre pendiente y el fin local.
  Como excepción a D-067, intentar siempre su envío prioritario, aun sin
  enlace o con otro lote en vuelo. Reservar un plazo configurable dentro
  del margen de corte. Una falla de persistencia debe informarse y compromete
  la recuperación. Sin confirmación registrada, reintentar automáticamente
  con alimentación y enlace, incluso en el encendido siguiente.

## Integración

### POST /integration/v1/records

Se mantienen el sobre `records`, los resultados individuales `results` y
la versión de la ruta. Cada original se interpreta según su propio
`schemaVersion`. En v2 son obligatorios `instanceId`, `producerId`,
`workSessionId`, `sessionSequence`, `recordId`, `sequence`, `kind`,
`definitionId`, `occurredAt` (UTC con Z), `timeValidity` y `payload`.

| Familia | Definición | Contenido |
| --- | --- | --- |
| EVENT | `station.session.started` | Inicio de alimentación de la Instancia, `payload: {}` |
| EVENT | `station.session.ended` | Inicio del apagado ordenado, `payload: {}` |
| DATA | `engine.rpm` o `engine.coolant_temperature` | Mismos campos de medición que en v1, incluidos subsistema, calidad, unidad y configuración efectivamente aplicada |

Los eventos de ciclo son independientes de una corrida, subsistema o
configuración. Se agregan a los 120 DATA de la corrida de una hora. El reloj
de las ocurrencias de un escenario debe ser coherente entre inicio, DATA y fin.

Registros reconoce por `(instanceId, recordId)`. Solo confirma después de
persistir. `ACCEPTED` y `ALREADY_STORED` retiran el pendiente al guardar la
respuesta. El reenvío idéntico preserva contenido, primera recepción UTC
(`receivedAt`) y visibilidad inicial (`visibleAt`). Ante `RETRY`, ausencia de
resultado o respuesta perdida se conserva el original pendiente.
`REJECTED` conserva el motivo para revisión sin bloquear otros originales.

Validar atómicamente, incluso ante envíos concurrentes, la correspondencia
biunívoca UUID–ordinal por Instancia y productor. Rechazar la reutilización
de un ID con otro contenido, otro inicio o cierre del mismo ciclo con ID
distinto y límites incompatibles con las ocurrencias ya aceptadas. Admitir
huecos de secuencia, cierre antes del inicio y DATA tardíos dentro de los
límites explícitos, inclusive en los extremos. La última ocurrencia usada
como cierre implícito admite corrección. Solo originales operativos con
tiempo válido y vínculo v2 participan en la vista. Preservar `REVIEW` y v1
fuera de ella. Resolver la fuente por ocurrencia y conservar la configuración
aplicada aunque cambie el catálogo.

### POST /integration/v1/work-sessions/activity

[Señal de actividad](ejemplos/actividad.json) autenticada con los mismos
controles técnicos. Incluye Instancia, productor, UUID y ordinal de ciclo,
`activitySequence` positiva creciente dentro del ciclo y `sentAt` UTC del
intercambio real. Reservar la secuencia de forma persistente antes de emitir.
Enviar inmediatamente al confirmar el inicio operativo, al recuperar el
enlace con el inicio ya confirmado y periódicamente mientras siga alimentada.
No encolar ni retransmitir. Tras una pérdida, generar la siguiente señal
con secuencia e instante nuevos. Se permiten saltos.

Aceptar solo para el último ciclo con inicio operativo y sin cierre. Exigir
avance de secuencia y reloj válido. Con antigüedad máxima A y tolerancia de
adelanto S, exigir `-S <= receivedAt - sentAt <= A`. Configurar la cadencia
y ambas tolerancias de modo que su suma sea menor al umbral de inactividad.
Serializar con los cambios de ciclo. Guardar de forma atómica el avance y
la evidencia con su primera recepción y visibilidad antes de responder 204.
Rechazar mensajes mal formados (400), sin autenticación o alcance (401/403)
y señales vencidas, repetidas, fuera de orden o de ciclo incompatible (409).
Una señal descartada no modifica la actividad.

## Reconciliación al corte

Aplicar las reglas en este orden a la evidencia visible a `asOf`.

1. **Finalizada** (`FINISHED`) si hay cierre explícito o cualquier original
   operativo de un ciclo superior. Prima el cierre explícito consistente.
   En su ausencia usar la máxima ocurrencia conocida del ciclo, incluso si
   solo consta el inicio. Los tardíos pueden corregirla sin reabrir el ciclo
   ni desplazar la sesión posterior. Conservar la procedencia solo internamente.
2. **En curso** (`IN_PROGRESS`) con evidencia de actividad del propio ciclo
   cuya última recepción válida tenga menos de 60 minutos (configurable).
3. **Finalización sin confirmar** (`END_UNCONFIRMED`) al alcanzar el umbral
   o si todavía falta evidencia. Una señal nueva y vigente permite volver a
   En curso. El silencio, los eventos, los DATA, los duplicados y el contacto
   general de la máquina no sustituyen la señal.

Los pulsos no intervienen en los límites. Un inicio desconocido queda nulo.
Solo hay duración en segundos completos con ambos límites y evidencia de fin
distinta del mero inicio. En otro caso se devuelve `null`. La duración del
ciclo no acredita horas de motor ni uso productivo.

## Consulta web

El [contrato OpenAPI](../web/openapi.yaml) define cinco GET bajo
`/api/v1/machines/{chassis}/work-sessions`. Gestión comprueba la sesión web
y el acceso vigente en cada solicitud, incluidas las páginas siguientes.
Las respuestas usan `Cache-Control: no-store`. Tras autorizar la máquina,
un UUID inexistente, ajeno o invisible al corte produce el mismo 404.

| Ruta relativa | Resultado |
| --- | --- |
| Colección | Página en orden de ciclo descendente. Fechas opcionales por intersección |
| `/latest` | Ciclo de mayor ordinal, incluso vacío o finalizado. Sin ciclos, 200 con `session: null` |
| `/{workSessionId}` | Estado, inicio, fin y duración del ciclo |
| `/{workSessionId}/measurements/latest` | Última lectura por variable en ese ciclo, sin heredar valores anteriores |
| `/{workSessionId}/measurements/history` | Una variable paginada por ocurrencia y luego ID, con intervalo opcional |

La primera consulta fija `asOf`. Reutilizarlo en detalle, resumen, series y
páginas. Conservar evidencia y política aplicable al corte. Publicar cambios
con visibilidad posterior a cortes ya emitidos, aun si la recepción precede
al corte. El vencimiento se evalúa en el propio corte. Una consulta nueva
incorpora correcciones y el paso del tiempo. La autorización siempre es actual.

Para listar por fechas, el primer instante conocido debe ser anterior a `to`
y el último mayor o igual a `from`. Usar el corte como extremo de un ciclo
abierto. Si faltan referencias temporales, omitirlo del filtro por fechas.
Sin fechas se incluyen todos los ciclos conocidos, incluso sin DATA.

Para la sesión completa filtrar por identidad. **Nunca usar el fin visible
como límite exclusivo automático.** Solo si se indican ambos extremos se
intersecta la sesión con `[from, to)` por ocurrencia. Un intervalo sin
muestras devuelve una página vacía. Se rechazan extremos sueltos o invertidos,
igualdad, parámetros repetidos y cortes futuros. El selector conserva el
ciclo analizado aunque comience otro.

## Escenario de contrato

Ejemplo ficticio del 15/01/2026 en UTC, independiente de la corrida de una hora.

- [Primer ciclo](ejemplos/primer-ciclo.json) iniciado a las 12:00 con una
  única medición válida de 0 rpm a las 12:03. El [nuevo encendido](ejemplos/nuevo-encendido.json)
  de las 12:05 permite cerrar el anterior a las 12:03.
- El segundo ciclo tiene actividad recibida a las 12:10. Al corte de las
  12:11 está en curso sin mediciones. A las 13:10 vence su vigencia.
- El [cierre tardío](ejemplos/cierre-tardio.json) del primer ciclo ocurrió
  a las 12:04 y se hace visible a las 13:11. Al corte de las 13:12 corrige
  la duración de 180 a 240 segundos. El [reenvío](ejemplos/respuesta-reenvio.json)
  conserva el original. El corte de las 12:11 sigue mostrando 180 segundos.

Desde la raíz, ejecutar `make contrato` según la [guía del backend](../../guia-backend.md).
Los ejemplos describen el intercambio previsto. Las pruebas de persistencia,
concurrencia, autorización y recuperación corresponden a los componentes.

## Fuentes y diagramas

- [Modelo conceptual](https://docs.google.com/document/d/1UYEDqmygLmPq49yW3M2uYx2d_IlaFIemfnpJWI8wz9c/edit) · [PlantUML](diagramas/modelo-conceptual.puml) · [Figura](diagramas/modelo-conceptual.png)
- [Diseño de plataforma](https://docs.google.com/document/d/19Twh3hXmds-d8IhhxrvqQUpINPeg9pSi3yKotonV4Go/edit)
  - [Clases de Registros](diagramas/clases-registros.png) · [PlantUML](diagramas/clases-registros.puml)
  - [Modelo documental](diagramas/modelo-documental.png) · [PlantUML](diagramas/modelo-documental.puml)
- [Diseño de Station](https://docs.google.com/document/d/1OQUfzkxnx2ZCBM5eBbHi2rJcabcJF7navQFB8yY4QzY/edit) y [contrato de integración](https://docs.google.com/document/d/1gE5UOsgvys2ZfEnKznHS53ZYaSF5zNEU-Wut-d-YLYA/edit)
- [Registro de incrementos](https://docs.google.com/document/d/1HEcfnedONjGtWyyDrDRskmFqxkQ3vq_fDSl03aKEdiA/edit) y [trazabilidad](https://docs.google.com/document/d/1DhqE3VO6oTLWiWkDSnQxOZMqx_2QpAl2phJYV9dCLEU/edit)
