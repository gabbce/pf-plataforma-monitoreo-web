# Guía del frontend

La compilación estándar permite ingresar, elegir una máquina autorizada
y consultar el resumen, las tendencias y el histórico por sesión de trabajo. El modo local
de escenarios usa los [ejemplos del contrato web](contratos/web/ejemplos/)
y los [criterios aprobados de las interfaces](diseno/interfaces-p1.md).
El [README del frontend](../frontend/README.md#requisitos) indica las
versiones de Node.js y npm.

Los escenarios de períodos fijos corresponden a la base visual inicial.
El [contrato de sesiones de trabajo](contratos/sesiones/README.md) describe
la consulta de P1-06. La [referencia visual por sesiones](diseno/interfaces-p1.md#refinamiento-de-p1-06)
describe la selección, la consulta y los avisos de actualización de la ficha.

## Instalar y ejecutar

Instala y comprueba la base desde la raíz del repositorio. Los comandos de
Make compilan y prueban también los módulos Java.

```sh
make instalar
make lint
make test
make build
```

La compilación estándar genera `frontend/dist/`. Compose construye y sirve
esta variante con la API en el mismo origen.

## Acceso y lecturas en Compose

Ejecuta `make dev` desde la raíz para arrancar el
[entorno central](../infrastructure/platform/README.md#arranque-diario) y
cargar la máquina ficticia y las cuentas de prueba. Abre
`http://localhost:8095/` y usa una cuenta de `make cuentas`. NGINX sirve la
aplicación y deriva `/api/v1` a Gateway. Gestión valida la sesión y los
permisos. El navegador administra las cookies.

La sesión web dura hasta 4 horas sin actividad o 12 horas desde el ingreso.
Con la pestaña visible y enfocada se registra actividad por interacción
(agrupada durante un minuto) o cada 5 minutos de observación pasiva. El
refresco de mediciones es independiente. La aplicación avisa 5 minutos antes
si hará falta ingresar de nuevo.

«Recordarme» es opcional y dura hasta 30 días desde el ingreso original.
Úsalo solo en un equipo personal. La credencial persistente se rota al
restaurar el acceso. «Cerrar sesión» revoca ambas credenciales y retira la
información en las demás pestañas. Sin «Recordarme» se usa una cookie de
sesión. En equipos compartidos cierra la sesión explícitamente, ya que
algunos navegadores pueden restaurar pestañas y cookies de sesión.

Al volver al primer plano se comprueba la autorización antes de reanudar
las lecturas. Ante un vencimiento, la pestaña conserva los controles en
memoria para la misma cuenta y vuelve a consultar los datos autorizados.
Una denegación impide la recuperación automática.

Para ver mediciones, ejecuta el [simulador de Station por ciclos](../infrastructure/auxiliary/README.md#ciclos-de-alimentación-y-sesiones-de-trabajo).
La ficha abre la sesión actual o la última conocida. Si no hay ciclos
visibles, los originales sin identidad de sesión quedan fuera de esta vista.
El contacto autenticado corresponde a la máquina. El resumen conserva la
última lectura de cada variable del ciclo seleccionado, incluso si es inválida.

Elige una sesión reciente en la ficha. «Sesión completa» incluye las
lecturas que coinciden con el cierre.
Al editar el intervalo, introduce las dos fechas en hora argentina. El inicio
se incluye y el fin se excluye. Solo cambian las tendencias. El cliente
reutiliza el corte UTC del servidor en el resumen, las dos series y todas
sus páginas. La ficha no deduce ausencias por distancia entre puntos.
Los puntos rojos representan valores válidos. Una cruz ámbar debajo del
trazado identifica una muestra sin valor utilizable e interrumpe la línea.

### Actualización automática de la ficha

Puedes dejar la ficha abierta antes de encender Station. La aplicación
consulta la API mientras la pestaña está visible, detecta el primer ciclo
y sigue los siguientes. Cada consulta completa reúne el selector, el resumen
y todas las páginas de las tendencias bajo un nuevo corte de Registros.
Gestión aporta por separado el último contacto autenticado de la máquina.
La actualización funciona con cualquier Station autorizada.

Al detectar un nuevo ciclo o la finalización del último, la ficha muestra
un aviso durante ocho segundos, visible también al consultar los gráficos.
El aviso no mueve el foco ni desplaza la página. La primera carga, la
selección manual y la recuperación de actividad del mismo ciclo no disparan
avisos de inicio. «Finalización sin confirmar» no anuncia un cierre.

Con inicio conocido, «Tiempo transcurrido» mide desde el inicio del ciclo
en curso hasta el corte. Al finalizar se muestra la duración informada por
Registros. Ninguna de las dos medidas acredita horas efectivas de motor.
En curso, el resumen y el detalle muestran la antigüedad de la lectura
desde su medición hasta el corte. El resumen indica además si sigue
[vigente](../infrastructure/platform/README.md#vigencia-de-las-mediciones).
Con finalización sin confirmar, solo se conserva la antigüedad en el resumen.
Al finalizar el ciclo, se omiten ambas indicaciones. El último contacto
por sí solo no renueva las mediciones ni confirma el fin de un ciclo.

Al seleccionar una sesión anterior o aplicar un intervalo, la ficha sigue
consultando ese ciclo. Si comienza otro, mantiene la selección y ofrece
«Ver sesión actual». El detalle abierto conserva la muestra elegida.
El histórico queda fuera de la actualización periódica.

Si falla una actualización, la ficha conserva el último conjunto completo,
avisa «Actualización pendiente» y reintenta automáticamente. El vencimiento
de la sesión web y la pérdida de permisos retiran también los paneles abiertos.
Ocultar la pestaña interrumpe la consulta. Al volver se inicia otra de inmediato.

Por defecto, la aplicación espera 3 segundos desde el fin de cada consulta
para iniciar la siguiente. Para cambiar la espera, define
`VITE_SESSION_REFRESH_MS` en milisegundos enteros positivos al compilar.
Por ejemplo, `VITE_SESSION_REFRESH_MS=5000 make dev` reconstruye el entorno
con una espera de 5 segundos. El cambio requiere recompilar el frontend.
La espera es independiente de las cadencias de adquisición, registro y
sincronización de Station y del umbral de inactividad de Registros.
Cada actualización solicita las series completas del período mostrado.
El tráfico y el tiempo de consulta crecen con la cantidad de muestras.

### Histórico de sesiones

«Ver historial», la tecla H y «Ver todas las sesiones» abren el listado
del chasis. Para buscar, completa ambas fechas y pulsa «Consultar».
Se incluyen los dos días completos en hora argentina y todas las sesiones
que se cruzan con ese período, aunque hayan empezado el día anterior.
«Restablecer» quita el filtro y vuelve a la primera página.

«Ver sesión» abre `/#/maquinas/{chasis}/historico/{workSessionId}` con la
sesión completa y RPM, o la primera variable disponible si no hay RPM.
Puedes cambiar la variable y elegir un intervalo dentro del ciclo. El
resultado se mantiene hasta pulsar «Consultar». El filtro se aplica a la
hora de ocurrencia, con inicio incluido y fin excluido.

El listado y el detalle abierto desde él comparten el corte `asOf`.
El gráfico reúne todas las páginas de mediciones de la consulta. La tabla
muestra hasta 20 filas por página. El navegador mantiene la serie completa
en memoria, por lo que el consumo crece con la cantidad de muestras.
«Todas las sesiones» recupera las fechas aplicadas, la página y el foco en
la sesión elegida. «Volver al resumen» conserva el ciclo y el intervalo de
la ficha mientras se permanece en la misma máquina.

En el histórico de una sesión, «Mostrar mediciones» despliega la tabla
compacta. La paginación conserva el foco. Al consultar otra variable o
período, la vista mantiene el resultado anterior con su encabezado mientras
carga el nuevo conjunto. La serie y la tabla cambian juntas.

### Explorar una tendencia

Recorre el gráfico o su eje horizontal con el mouse. La guía vertical
marca la muestra más próxima en el tiempo. El cuadro muestra hora, valor,
unidad y calidad. Haz clic para abrir esa misma lectura y
consultar la recepción, la fuente y la configuración aplicada.

En una pantalla táctil, toca para abrir una lectura o desliza un dedo
horizontalmente para explorar. Usa las flechas junto al contador para
recorrer registros coincidentes y «Ver detalle» para abrir el seleccionado.
Con teclado, enfoca el gráfico, recorre las muestras con las flechas
izquierda y derecha y pulsa Intro. Escape cierra el panel y devuelve el
foco al control que abrió el detalle.

Arrastra con el mouse para ampliar un tramo o separa dos dedos sobre el
gráfico. También puedes usar «Ampliar», «Reducir» y «Restablecer zoom».
La ampliación es local y conserva los filtros, la tabla y el corte de la
consulta. Las dos tendencias comparten el período consultado, pero puedes
ampliar y restablecer cada una por separado.
La actualización conserva la ampliación y el registro abierto mientras
sigan siendo aplicables a la consulta.

Un error recuperable permite reintentar. Ante sesión vencida o pérdida
de permiso se retira el contenido de la máquina.

## Recorrido local con escenarios

Inicia Vite en modo de escenarios para recorrer las vistas con los ejemplos.

```sh
make escenarios
```

Abre la URL que indica Vite y usa las credenciales ficticias de
[`login-request.json`](contratos/web/ejemplos/login-request.json). El
ingreso y las consultas se resuelven localmente. La sesión de prueba se
reinicia al cerrar sesión o recargar. Selecciona una
[variante](../frontend/README.md#escenarios-locales) con `?scenario=`
antes del fragmento `#`, por ejemplo `/?scenario=dense#/`. Sin parámetro
se ejecuta el recorrido normal.

Usa Bash desde la raíz para previsualizar la compilación de escenarios
en un directorio temporal independiente de `frontend/dist/`.

```sh
salida_escenarios=$(mktemp -d -t pfc-frontend.XXXXXXXX)
npm --prefix frontend run build -- --mode escenarios --outDir "$salida_escenarios"
npm --prefix frontend run preview -- --outDir "$salida_escenarios"
```

## Mantener los componentes

Usa las skills del [catálogo frontend](skills-frontend.md) al abrir Codex
desde la raíz. Consulta las reglas del PFC sobre diseño, contrato y
gráficos antes de aplicar la guía de cada biblioteca.

La CLI de shadcn se instala con el lockfile. Desde `frontend/`, consulta
la base configurada y agrega el componente necesario.

```sh
npx --no-install shadcn info --json
npx --no-install shadcn add <componente>
```

Conserva la base Radix configurada en [`components.json`](../frontend/components.json)
y reutiliza los componentes existentes antes de agregar otros. Los
generados quedan en `src/components/ui/`. El tema Canavesio se define en
[`index.css`](../frontend/src/index.css) y el logotipo original reside en
[`brand/`](../brand/). Revisa el código generado, las dependencias y el
lockfile si la CLI los modifica. Repite las comprobaciones afectadas
cuando un componente se comparta entre vistas.

## Verificar los recorridos

Las pruebas de interfaz automatizadas utilizan Chromium. Instálalo una vez
con `npm --prefix frontend exec -- playwright install chromium` y ejecuta
`make test-web`. Las pruebas controlan las respuestas del servidor para
verificar los estados de autorización, el reintento y la navegación.
Para usar la API real, comprobar la sincronización de Station y medir la
respuesta del histórico, sigue la [aceptación integrada de P1-06](../infrastructure/auxiliary/README.md#aceptación-integrada-de-p1-06).

Abre Chrome a 360, 768 y 1366 px. Contrasta navegación, jerarquía visual,
legibilidad y marca con la [guía inicial de Figma](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=13-3779)
y la [ficha de interfaces](diseno/interfaces-p1.md). En móvil activa la
emulación táctil. Comprueba que el contenido se pueda leer y operar sin
desplazamiento horizontal de la página. Para revisar P1-06 usa el
[recorrido por sesiones](diseno/interfaces-p1.md#recorrido-de-revisión)
con sus propios datos de ejemplo.

En Compose, abre el chasis `000123` con una cuenta autorizada y recarga el
detalle. Una cuenta sin asociación recibe un listado vacío y un acceso
directo denegado. Tras cerrar sesión, verifica que Atrás, recargar o abrir
`/#/maquinas/000123` soliciten el ingreso. Confirma que el contacto nulo
se muestra como «Sin contacto registrado».

En el modo de escenarios, usa `sessions` para alternar entre un ciclo vacío y
una lectura única de cero en el cierre. Comprueba también `no-sessions`,
`finished` y `unconfirmed`.

En `/?scenario=session-history#/`, abre el histórico del chasis `000123`.
La segunda página contiene una sesión ficticia del 14/01/2026 a las 23:50
al 15/01/2026 a las 00:10. Busca cada día por separado para localizar el
mismo ciclo. Abre «Ver sesión» y compara las 21 muestras de RPM con las dos
páginas de la tabla. La lectura de las 23:57 es inválida y la del cierre
es un cero válido.

Los siguientes recorridos corresponden a la base inicial por períodos fijos.

| Recorrido | Comprobación esperada |
| --- | --- |
| Acceso, máquinas, detalle e histórico | Ingresa con los datos ficticios y abre el chasis `000123`. Distingue el último contacto de la fecha de medición. Vuelve del histórico al resumen y comprueba que se conserva el contexto. Tras cerrar sesión, Atrás vuelve a solicitar el ingreso si la ruta anterior estaba protegida. |
| Selector y panel | Abre el selector con teclado, elige «Última hora» y comprueba que ambas tendencias usan el período. Abre «Ver detalle» con Enter, cierra con Escape y verifica que el foco vuelve al disparador. En móvil repite con toques y comprueba el panel de ancho completo. |
| Histórico y paginación | Abre el histórico desde «Última hora». Inicia con RPM, desde 08:11 hasta 09:11 del 15/01/2026 en hora de Argentina. Hay diez registros, con un cero válido. Cambia de página y comprueba que el gráfico conserva el intervalo completo. Toca la parte izquierda de una fila móvil y verifica que abre esa lectura. |
| Filtros | Cambia la variable sin pulsar «Consultar». El resultado visible conserva la consulta aplicada. Introduce un fin igual o anterior al inicio y comprueba el mensaje en el filtro. Corrige y pulsa «Consultar». Al volver al resumen, cambia el período y regresa al histórico. Se conservan los filtros propios del histórico, incluso si se habían inicializado sin editar. |
| Carga, vacío y error | Usa `loading`, `empty-machines` y `error`. Comprueba la carga en el área consultada, el mensaje de lista vacía y la recuperación del histórico con «Reintentar». Para un histórico vacío consulta un intervalo previo al 15/01/2026. |
| Acceso denegado y expiración | Usa `denied` y `expired`. En el primer caso comprueba el mensaje sin datos operativos. En el segundo, el primer intento de abrir el detalle devuelve al ingreso y permite volver a acceder. Prueba también credenciales inválidas y el mensaje genérico. |
| Calidad, vigencia y huecos | Usa `quality`, `stale`, `partial` y `gap`. La invalidez de RPM figura en resumen, tabla y panel, sin dibujar un valor usable. Las lecturas desactualizadas conservan su valor y fecha. Una variable ausente deja visible la otra. El hueco conocido de temperatura interrumpe el trazo. |
| Muestras densas y recepción tardía | Con `dense`, usa «Consultar muestras» para abrir una lectura intermedia por teclado o tacto. Contrasta el valor, la calidad y la hora con la tabla. Con `late` revisa el registro ocurrido a las 09:04:30 y recibido a las 09:12:00. El detalle conserva ambas horas y el contexto original. |

El modo de escenarios comprueba la presentación, la interacción y el
uso de los ejemplos. El acceso, la autorización y las consultas mediante
las API reales se verifican en las cards funcionales del
[Prototipo 1](https://github.com/gabbce/pf-plataforma-monitoreo-web/milestone/1).

## Mantener la referencia de diseño

1. Localiza el marco desde la guía editable de Figma y revisa la ficha
   de interfaces, el [cierre de revisión visual](diseno/cierre-p1/cierre.md)
   y la [card que aplica](https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/16).
2. Si hay una discrepancia, señala el marco, el criterio escrito y el
   comportamiento observado. Aplica el criterio aprobado mientras se
   acuerda el ajuste.
3. Cuando se apruebe un cambio, actualiza el marco y la ficha que lo
   describen. Enlaza la nueva referencia desde la issue pertinente y
   comprueba los recorridos afectados en los anchos aplicables. Conserva
   identificadas las capturas que corresponden a una revisión anterior.
