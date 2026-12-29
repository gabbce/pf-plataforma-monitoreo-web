# Interfaces del P1

Fecha de la base inicial: 04/11/2026.

## Estado y alcance

El alcance del P1, la dirección visual y los criterios de interacción de esta ficha fueron aprobados por el responsable el 04/11/2026. La base aprobada se utilizó para construir el prototipo editable en Figma. El responsable revisó la presentación y solicitó ajustes en el detalle de lectura y el selector de período, que fueron incorporados. La referencia se consolida para continuar con P1; los cuatro hallazgos de la revisión fueron corregidos y comprobados visual y estructuralmente. El responsable ejecutó y confirmó satisfactoriamente la prueba de recorrido interactivo; el cierre distingue esa comprobación manual de las verificaciones del agente.

Este documento es una referencia de diseño de interfaz ligada al prototipo; no sustituye las fuentes canónicas ni acredita implementación o validación funcional.

## Refinamiento de P1-06

La [guía de sesiones en Figma](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=83-4137) y su [recorrido interactivo](https://www.figma.com/proto/u4Pk0hh7Cdh0AoKbfLbXpH/Plataforma-de-monitoreo?page-id=83-4136&node-id=83-4137&starting-point-node-id=83-4137&scaling=scale-down) corresponden a [P1-06.7 · #51](https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/51). El responsable aprobó esta referencia para la [ficha y las tendencias](https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/43) y el [histórico de sesiones y mediciones](https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/44). La prueba manual documentada para la base inicial corresponde al recorrido anterior.

| Ancho | Actual | Última finalizada | Cruce de medianoche | Listado | Histórico | Selección agrupada |
| --- | --- | --- | --- | --- | --- | --- |
| 1366 px | [Ficha](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=83-4138) | [Última](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=92-16743) | [Intervalo](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4171) | [Sesiones](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4173) | [Mediciones](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4206) | [Muestras](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4192) |
| 768 px | [Ficha](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4234) | [Última](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=92-17525) | [Intervalo](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4241) | [Sesiones](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4243) | [Mediciones](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4276) | [Muestras](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4262) |
| 360 px | [Ficha](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4304) | [Última](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=92-18235) | [Intervalo](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4311) | [Sesiones](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4313) | [Mediciones](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4346) | [Muestras](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=85-4332) |

### Sesión y resumen

- Al abrir la máquina, mostrar completa la sesión actual o, si no la hay, la última conocida, aunque esté finalizada o sin mediciones. El selector incluye las recientes, «Ver todas las sesiones» y el regreso a la actual. Una máquina sin sesiones tiene su propio estado vacío.
- Usar la identidad del ciclo y el mismo corte `asOf` para estado, límites, resumen, series y páginas, según el [contrato de consulta](../contratos/sesiones/README.md#consulta-web). El contacto autenticado pertenece a la máquina. Una sesión anterior lleva «Resumen histórico». Cada variable presenta su última medición del ciclo, sin arrastrar valores de otro.
- Mostrar inicio, fin y duración según disponibilidad. Un límite desconocido queda sin determinar. El tiempo de alimentación no acredita trabajo efectivo. Mostrar «En curso», «Finalización sin confirmar» o «Finalizada» según el [estado al corte](../contratos/sesiones/README.md#reconciliación-al-corte). Ambos tipos de cierre tienen idéntica presentación, sin calificadores. El contacto y la antigüedad de una lectura no determinan el estado.
- Si aparece otro ciclo mientras se analiza una selección, avisar y ofrecer «Ver sesión actual». Mantener la selección y el intervalo hasta que el usuario decida cambiar. Distinguir carga inicial, error con reintento y actualización pendiente con el último conjunto coherente. Al vencer la sesión web o perder el permiso, retirar las lecturas, incluido cualquier panel abierto, y ofrecer el acceso o la salida correspondiente.

### Intervalos, listado y mediciones

- «Sesión completa» consulta por identidad e incluye la lectura que coincide con el cierre. «Intervalo personalizado» limita ambas tendencias a `[desde, hasta)` dentro del ciclo, incluso entre días. El último valor del resumen sigue siendo el de la sesión. Indicar el extremo exclusivo, validar ambos límites y el orden antes de aplicar. Permitir restablecer la sesión completa.
- El listado ordena los ciclos del más reciente al más antiguo. Las fechas locales de Argentina buscan por intersección, desde el comienzo del primer día hasta el comienzo exclusivo del día siguiente al último. Conservar página y filtros aplicados al entrar a una sesión y volver. Diferenciar una búsqueda sin coincidencias de un intervalo sin lecturas.
- «Ver historial» («Historial» en móvil) y el atajo H abren «Histórico de sesiones» de la máquina. La consulta empieza por el listado, incluso si se estaba viendo una sesión con las tendencias recortadas. «Ver sesión» abre «Mediciones de la sesión» para el ciclo elegido, inicialmente completo, con RPM como primera variable. «Todas las sesiones» vuelve al listado de origen.
- El detalle permite consultar todas las mediciones de la sesión, una variable a la vez, y acotar el intervalo dentro del ciclo. Editar variable, fechas o período conserva los resultados aplicados hasta «Consultar». Actualizar gráfico y tabla juntos. Paginar la tabla sin recortar la serie a la página visible.
- En la ficha y en las mediciones de la sesión, explorar por posición horizontal en el gráfico o su eje temporal. La guía vertical y el cuadro opaco identifican el registro más próximo con instante, valor, unidad y calidad. El clic abre directamente la lectura resaltada. El panel amplía la información con recepción, fuente y configuración aplicada. Al salir del gráfico con el mouse, retirar el cuadro.
- Distinguir el tipo de entrada en cada gesto. Un toque abre la lectura y un deslizamiento horizontal permite explorar. Las flechas del teclado y los controles táctiles recorren por ocurrencia e identificador todos los registros, incluso los coincidentes. Conservar los ceros válidos y distinguir las lecturas inválidas. Interrumpir la línea en lecturas inválidas y huecos conocidos.
- Ampliar el intervalo horizontal con arrastre de mouse, pinza de dos dedos o botones accesibles. Mantener los ejes, las unidades y etiquetas legibles a cada escala. Cada tendencia de la ficha permite ampliar y restablecer su propia vista. Ambas comparten el período consultado. El zoom no altera el filtro ni el corte. Al refrescar la misma consulta, mantener el intervalo ampliado y el detalle por identidad del registro mientras corresponda.
- En la aplicación conectada, la tabla de la sesión se presenta plegada con el total de mediciones. Al paginar o consultar, conservar el foco y la posición de lectura. Mostrar el último resultado con sus propios filtros hasta disponer del nuevo conjunto completo. Retirar los datos al perder la autorización.

### Recorrido de revisión

Los datos del 3 y 4 de noviembre de 2026 son ficticios, en hora argentina. Los campos y cambios de estado de Figma recorren ejemplos preparados. La consulta libre, el refresco real y la gestión del foco en el navegador se comprobarán en la aplicación.

1. Elegir un ancho en la guía. Comparar la apertura en curso con «Última sesión finalizada». En la sesión de las 23:55, acotar de 23:58 a 00:03 y comprobar que la última muestra visible sea la de las 00:02. Probar fechas invertidas y restablecer el ciclo completo.
2. En escritorio, pasar el puntero por una muestra intermedia de la ficha, cambiar de punto y salir del gráfico. Confirmar que el detalle cambia y desaparece sin hacer clic. Repetir en el gráfico de la sesión. En la aplicación, probar en tablet y móvil el toque directo, el recorrido táctil de lecturas coincidentes y la pinza sin apertura del panel. Contrastar con la tabla y el panel, incluido el cero al cierre y la calidad inválida.
3. Abrir el historial desde la ficha y verificar que aparece el listado. Consultar por fecha, entrar a la sesión de las 23:55 y comprobar que comienza completa, incluida la lectura de las 00:04. Cambiar de variable y comparar antes y después de «Consultar». Volver mediante «Todas las sesiones» y repetir desde la segunda página sin filtro.
4. Comparar los casos de sesión vacía, máquina sin sesiones, inicio desconocido, nuevo ciclo y pérdida de acceso desde la guía. Los atajos de demostración incluyen Intro en la guía, S para el selector y H para el listado desde la ficha, Esc para cerrar el panel y G para volver a la guía.

En la aplicación, recorrer los controles en orden de lectura con Tab y Mayús+Tab, con foco visible. Permitir elección mediante teclado, activación con Intro o espacio y cierre con Esc. Al abrir un diálogo, trasladar el foco a su interior y al cerrar devolverlo al control de origen. Mantener alternativas por tabla o lista para cada punto, objetivos táctiles de al menos 44 × 44 px y mensajes de estado y error perceptibles sin depender del color.

## Base visual inicial

Las secciones siguientes conservan la referencia de [#16](https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/16), sus capturas y su revisión. Las ventanas fijas pertenecen a esa versión. Para P1-06 se aplica el [refinamiento por sesiones](#refinamiento-de-p1-06).

- Cuatro vistas: acceso, máquinas autorizadas, detalle de máquina e histórico.
- Dos variables: RPM del motor y temperatura del refrigerante.
- Dirección visual clara: logo de Canavesio y rojo de marca, navegación superior, fondo blanco, separadores discretos y poco uso de contenedores.
- El detalle presenta últimos valores con sus unidades y fecha de medición, último contacto con la máquina y tendencias recientes debajo.
- Las aclaraciones de simulación no forman parte de la interfaz operativa. La procedencia y las limitaciones de los datos de prueba se documentan en los escenarios.
- Ocurrencia y recepción conservan significados distintos. La recepción y otros metadatos se consultan mediante el detalle de la variable.
- Se muestran las fechas y horas de Argentina, sin etiqueta de zona horaria ni configuración de zona en P1. Se conserva el instante UTC original en el intercambio y almacenamiento.
- La vista podrá crecer con otras variables mediante desplazamiento vertical en incrementos posteriores.
- La base inicial aún no representa ciclos de alimentación ni estados operativos.

Referencia visual elegida:

![Detalle con últimos valores y tendencias recientes](estado-actual-p1.png)

## Criterios de interacción aprobados

### Navegación y acceso

- Recorrido: acceso → máquinas autorizadas → detalle → histórico.
- El formulario se centra en el espacio disponible debajo de la cabecera y permite desplazarse en pantallas bajas. Presenta usuario, contraseña, «Recordarme» opcional, acción de ingreso y mensaje de error genérico.
- La ruta de navegación queda a 16 px de la cabecera y a 12 px del contenido siguiente. Autenticación y navegación conservan el mismo ancho máximo de página.
- Después de ingresar se muestra la lista autorizada, aunque inicialmente contenga una sola máquina.
- El listado identifica cada máquina por su chasis, preservando los ceros iniciales, muestra el último contacto y permite abrir su detalle.
- La selección de máquina se mantiene al navegar entre detalle e histórico.
- Una sesión web vencida solicita un nuevo ingreso. Un acceso denegado no revela datos de la máquina.

### Detalle de máquina y tendencias

- Cada variable presenta nombre, último valor disponible, unidad, fecha de medición y enlace «Ver detalle».
- El último contacto autenticado se presenta como «Último contacto con la máquina», separado de la fecha de las mediciones.
- El selector de tendencias comparte el período entre ambos gráficos. Las opciones iniciales de interfaz son «Últimos 10 min», «Última hora» y «Últimas 24 h», con diez minutos por defecto. Son ventanas de consulta, no parámetros de monitoreo de la máquina.
- En escritorio y tablet, el período se selecciona mediante una lista desplegable anclada debajo del campo. El campo incluye un indicador de despliegue; la lista resalta la selección y se cierra al hacer clic fuera, sin oscurecer el fondo. En móvil se mantiene la presentación compacta anterior.
- La ventana reciente se refiere al momento de consulta. Un período sin registros muestra ausencia de datos; no se desplaza silenciosamente hasta datos antiguos.
- Los gráficos tienen el mismo eje temporal, escalas y unidades independientes y puntos correspondientes a registros disponibles.
- Pasar el puntero por un punto, o seleccionarlo en móvil, permite consultar su valor y fecha.
- Una actualización de datos conserva el período seleccionado, la posición de lectura y el detalle abierto. La cadencia se concretará como configuración de implementación, sin un valor fijado por este diseño.
- «Ver historial» abre la consulta histórica de la misma máquina e incorpora como intervalo inicial la ventana reciente que se estaba consultando.

### Detalle de variable

- Se abre en un panel lateral en escritorio y una vista de ancho completo en móvil.
- El detalle utiliza una cabecera con cierre, identificación de variable y chasis, un bloque de valor y calidad y filas alineadas para medición y recepción.
- Presenta nombre, valor cuando sea válido, unidad, calidad, ocurrencia completa y recepción completa. La antigüedad figura en el detalle solo si la sesión está en curso.
- La antigüedad se calcula desde la ocurrencia hasta el corte de la consulta. El resumen la muestra para la última lectura en curso y cuando la finalización sigue sin confirmar. En sesiones finalizadas se omiten la antigüedad y la vigencia.
- Puede cerrarse sin perder el contexto del resumen.
- Los metadatos conservan los valores y el contexto correspondientes al registro consultado.

### Histórico

- Consulta de una variable por vez. RPM es la selección inicial al ingresar desde «Ver historial».
- Filtros de inicio y fin con fecha y hora, selector de variable y acción «Consultar».
- El intervalo inicial se hereda del detalle. Los filtros se mantienen al volver a la máquina y regresar al histórico durante la navegación.
- Las fechas introducidas y mostradas se interpretan en hora de Argentina. Inicio posterior al fin genera un mensaje junto al filtro y no ejecuta la consulta.
- Gráfico y tabla representan la misma variable y período, ordenados por ocurrencia.
- La tabla muestra fecha de medición, valor y unidad; la calidad se señala cuando afecte la interpretación y los metadatos completos permanecen accesibles desde el registro.
- Si la tabla necesita paginación, se muestran el total y los controles; el gráfico representa el intervalo consultado, no solamente la página visible. No hay truncamiento silencioso.
- CSV, observaciones y alertas quedan fuera de P1.

### Estados alternativos

- Carga inicial: indicador en el área afectada.
- Sin máquinas autorizadas: mensaje específico, sin listado vacío ambiguo.
- Sin mediciones o sin resultados en el período: mensaje contextual; ausencia no equivale a cero.
- Dato inválido: no se presenta su número como una lectura utilizable. Se muestra una indicación textual y el detalle disponible; no se reemplaza silenciosamente por un valor válido anterior.
- El resumen en curso muestra la vigencia por variable según la configuración de Registros. Una lectura desactualizada conserva su hora, calidad y valor si es válido. Sin regla aplicable, la vigencia es desconocida.
- Una variable sin información no oculta la otra.
- Los gráficos no conectan huecos ni registros inválidos como si hubiera continuidad. Los registros sujetos a revisión permanecen fuera de la consulta operativa normal.
- Error de consulta: mensaje y acción «Reintentar». Si se conserva una consulta anterior, se identifica como anterior.
- La ausencia de contacto no se presenta como apagado ni como falla mecánica.
- Ningún estado depende solamente de un color.

### Adaptación visual

- Revisar las vistas a 1366, 768 y 360 px.
- Dos columnas para lecturas y gráficos cuando el ancho lo permita; una columna en móvil.
- En móvil, mantener juntas la lectura y la tendencia de cada variable. Se conserva un único selector de período.
- Desplazamiento vertical de la página. El historial conserva legibilidad sin reducir excesivamente el texto; la tabla puede tener desplazamiento horizontal identificado si es necesario.
- Las nuevas variables de incrementos posteriores podrán agruparse por subsistema, sin introducirlas en P1.

## Prototipo en Figma

[Archivo editable](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH) · [Guía de revisión](https://www.figma.com/design/u4Pk0hh7Cdh0AoKbfLbXpH?node-id=13-3779).

Construido el 04/11/2026. La guía ofrece entradas para escritorio, tablet, móvil y estados alternativos. Para recorrerlo, abrir la guía y usar la presentación de prototipo de Figma.

Incluye las cuatro vistas a 1366, 768 y 360 px, panel de detalle de variable, selección de período y variable, tendencias, tabla histórica y once estados alternativos. Las variantes de período y variable conservan el contexto al navegar entre resumen e histórico.

El lienzo utiliza textos, vectores y componentes editables. El logo conserva su vector y rojo originales; las acciones pequeñas usan un rojo ligeramente más oscuro para mejorar el contraste sobre blanco.

La verificación estructural inicial comprobó los destinos, 180 enlaces de registros y 52 condiciones de conservación de la selección, sin incidencias en esos controles. La revisión posterior identificó cuatro hallazgos de coherencia e interacción; esa verificación inicial no los cubría. Se inspeccionaron capturas de las composiciones principales, contenido móvil desplazable, estados de calidad y paneles.

Límites de esta evidencia:

- Los datos son fijos y los campos de usuario, contraseña y fechas no admiten entrada libre en el prototipo.
- No se ejecutan autenticación, consultas reales ni API.
- Los enlaces se comprobaron estructuralmente; no se automatizó una ejecución de clics en el reproductor.
- La revisión visual y los ajustes solicitados no acreditan implementación de software ni validación funcional o física. Los pendientes se conservan en el informe de revisión.

[Evidencia de verificación inicial](verificacion-figma-p1.json).

Ajuste posterior a las capturas del informe de revisión, del 04/11/2026: se reformateó el detalle de lectura y se sustituyó el selector central de escritorio y tablet por listas ancladas. [Verificación del ajuste](verificacion-ajustes-detalle-selector-p1.json). Las observaciones fueron corregidas posteriormente; el [cierre de revisión](cierre-p1/cierre.md) conserva el resultado y sus límites.


## Trazabilidad con las tareas del P1

| Tarea | Referencia de interfaz |
|---|---|
| [P1-03 · Acceder a una máquina autorizada](https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/3) | Acceso, máquinas autorizadas, sesión vencida y acceso denegado. |
| [P1-06 · Consultar evolución y vigencia](https://github.com/gabbce/pf-plataforma-monitoreo-web/issues/6) | Selección de sesión, detalle, tendencias, panel de lectura, histórico, filtros y estados de consulta o calidad. |

Los criterios aprobados de esta ficha orientan la implementación. Cuando una interacción del prototipo difiera, se conserva el criterio documentado y se consulta el [informe de revisión](revision-p1/revision.md). Sus cuatro hallazgos se corrigieron: coherencia de calidad entre resumen e histórico, área táctil del detalle móvil, consulta de puntos intermedios y aplicación de filtros mediante «Consultar». El [cierre de revisión](cierre-p1/cierre.md) registra la evidencia visual y estructural y el estado de la prueba interactiva.

Las evidencias corresponden a verificaciones realizadas en momentos distintos. Las capturas del informe preceden al ajuste de panel y selector; la [verificación del ajuste](verificacion-ajustes-detalle-selector-p1.json) documenta ese cambio posterior. No se presentan como capturas del estado más reciente.

Los recursos de marca originales se conservan en [brand/](../../brand/). No se incorporan los metadatos `Zone.Identifier` de Windows. La [imagen elegida](estado-actual-p1.png) conserva la dirección visual; el archivo editable y los criterios de esta ficha precisan las interacciones.

## Revisión del prototipo en Figma

- Recorrido principal completo de las cuatro vistas.
- Apertura y cierre del detalle de variable.
- Filtros, gráfico y tabla del histórico.
- Estados alternativos y adaptación a los tres anchos.
- Correspondencia entre valores destacados, puntos del gráfico e instantes.
- Las interacciones del prototipo representan el comportamiento previsto; no validan las API, la adquisición ni el funcionamiento físico.

## Contexto operativo actualizado

El [contexto operativo de Drive](https://docs.google.com/document/d/1lcZKgqRuqjYk7nvfggFXdzPMhiSFWBaJg3ZnRPmm7cU/edit) incorpora la referencia de interfaces del P1, sus límites y el estado de verificación. La actualización fue comprobada mediante lectura nativa, conservando el contenido previo. La prueba de recorrido interactivo fue ejecutada y confirmada satisfactoriamente por el responsable.

## Referencias

- [Registro de incrementos de desarrollo y validación](https://docs.google.com/document/d/1HEcfnedONjGtWyyDrDRskmFqxkQ3vq_fDSl03aKEdiA/edit).
- [Diseño detallado de la plataforma](https://docs.google.com/document/d/19Twh3hXmds-d8IhhxrvqQUpINPeg9pSi3yKotonV4Go/edit).
- [Gestión avanzada de sesiones pendiente de evaluación](../pendiente-p2-sesiones.md).

La aprobación de los criterios se registra en esta ficha. Las tareas P1-03 y P1-06 de GitHub enlazan esta referencia y el archivo de Figma. La referencia y sus límites se incorporaron al contexto operativo en Drive. La prueba de recorrido manual fue confirmada por el responsable; no se acredita funcionalidad de software.
