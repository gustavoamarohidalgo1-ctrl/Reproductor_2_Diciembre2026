# Validación del APK optimizado

Este módulo ejecuta las pruebas de servicio/reinicio/continuidad mediante el protocolo
Media3 contra `:app:benchmark`, con R8 y reducción de recursos activos. Las fuentes se
comparten con las pruebas debug mediante `stageServiceTests`; no hay una segunda copia
mantenida manualmente ni dependencia de clases internas del APK de producción.

```bash
ANDROID_SERIAL=emulator-5554 ./gradlew :validation:connectedBenchmarkAndroidTest
```

El controlador y runner del test llevan sus propias bibliotecas. AGP8.7.3 normalmente
excluye dependencias compartidas con el APK, aunque R8 haya eliminado sus clases; esto
hace fallar el runner antes de empezar. `self-instrumenting` evita esa exclusión. Como
este modo también genera un targetPackage propio, el adaptador documentado de
`ProcessTestManifest` fija el target a `com.reproductor.audiolibros` y comprueba que exista
exactamente uno. Es una adaptación del arnés ligada a AGP8.7.3; hay que verificarla al
actualizar AGP. No cambia el APK, firma, exportación del servicio ni controles de UID.

Antes de validar una actualización del arnés, comprueba el manifiesto binario con
`aapt2 dump xmltree validation-benchmark.apk --file AndroidManifest.xml`: el paquete
del test debe ser `com.reproductor.audiolibros.validation` y el target de instrumentation
`com.reproductor.audiolibros`. Ambos APK se firman con la misma clave local de pruebas.

Las pruebas directas de almacenamiento y del sink float/gapless permanecen en
`:app:connectedDebugAndroidTest`; este módulo comprueba el motor optimizado a través
de su servicio real. El ensayo prolongado es optativo, activado con
`continuitySoakSeconds`; sin ese argumento se omite deliberadamente.

## Medir la recuperación de volumen con la pantalla apagada

En la versión 2.1.16 (código 30) el mínimo multimedia es 4. El ensayo empieza con el teléfono
encendido y desbloqueado, reproduce una pista, cierra la actividad y apaga la pantalla.
Sustituye el audio seleccionado en la instalación usada para la prueba y modifica temporalmente
el volumen multimedia del teléfono.

En el Redmi se usa una copia con un identificador de aplicación propio y un APK de validación
que apunta a esa copia. Así los marcadores, la cola y las preferencias de la instalación
habitual quedan separados. Con ambos APK de pruebas instalados, comprueba el paquete de
instrumentación y su destino. El módulo estándar apunta a la instalación habitual.

```bash
adb -s "$ANDROID_SERIAL" shell pm list instrumentation
```

Para medir una pulsación, usa el paquete de validación correspondiente. Este ejemplo usa el
identificador de la copia de pruebas del Redmi.

```bash
PAQUETE_VALIDACION=com.reproductor.audiolibros.prueba.recuperacion20261202.validation
adb -s "$ANDROID_SERIAL" shell am instrument -w -r \
    -e measureVolumeFloorLatency true \
    -e volumeFloorLatencySource volumeDownKey \
    -e class 'com.reproductor.audiolibros.PlaybackServiceInstrumentedTest#latencyScreenOffVolumeFloor' \
    "$PAQUETE_VALIDACION/androidx.test.runner.AndroidJUnitRunner"
```

En modo `volumeDownKey`, la instrumentación inyecta los eventos de pulsar y soltar la tecla.
Primero comprueba que Android baje de 5 a 4 sin encender la pantalla. Después registra ocho
pulsaciones aisladas y dieciséis en ráfaga, empezando cada muestra en 4. Para ensayar una
orden directa de software usa `-e volumeFloorLatencySource setStreamVolume`.

Las líneas `volumeLatency` expresan los tiempos en microsegundos y miden el índice de
volumen que informa Android. El cronómetro empieza antes de enviar la orden.

- `elapsedUs` mide hasta la lectura que vuelve a mostrar 4 tras haber observado un nivel inferior.
- Si el sondeo solo ve el mínimo, `sawLow=false` y `elapsedUs=-1`. En ese caso,
  `upperBoundUs` acota el tiempo hasta la primera lectura de 4. La bajada pudo ocurrir
  entre lecturas o la tecla pudo dejar el nivel en 4. Estas muestras se contabilizan
  aparte al resumir las recuperaciones observadas.
- `keyEventPairUs` mide cuánto tardó en retornar la inyección de los dos eventos.
  En modo `setStreamVolume`, `setterUs` mide el retorno de la llamada que solicita el nivel 3.

La prueba `mediaVolumeFloorOnlyAppliesDuringPlayback` admite
`-e volumeFloorScreenOnBackground true` para comprobar la recuperación con la pantalla
encendida en Inicio y en Ajustes. Se puede combinar con `-e volumeFloorScreenOff true`
para comprobar ambas situaciones en una misma ejecución en el dispositivo de pruebas.

Con la pantalla apagada también se envían 12 pulsaciones sin esperar la recuperación entre ellas.
`settledAfterLastOf12KeysMs` indica cuánto pasó desde que terminó de enviarse la última
tecla hasta la primera lectura de 4 que se mantuvo al menos 250 ms. Android puede seguir
procesando teclas durante ese intervalo. La prueba también envía dos pulsaciones de subir
después de una de bajar y comprueba que la pausa permite mantener el volumen en 3.

El diagnóstico opcional `-e volumeFloorConcurrentWriters true` añade dos órdenes de
software inmediatas, primero a 3 y después a 6. En el Redmi se observó que esa segunda
orden puede cruzarse con una corrección ya enviada y acabar en 4. La lectura del índice
y la orden de corregirlo son operaciones independientes.

## Medir en Inicio y Ajustes

Con el teléfono desbloqueado y la pantalla encendida, instala la copia de pruebas y su APK
de validación. El comando siguiente ejecuta cuatro ensayos consecutivos. Cada uno reproduce
la pista de prueba, deja la actividad del reproductor en segundo plano y comprueba que
Inicio o Ajustes está en primer plano. Usa el paquete de validación que aparece en
`adb -s "$ANDROID_SERIAL" shell pm list instrumentation`.

```bash
PAQUETE_VALIDACION=com.reproductor.audiolibros.prueba.recuperacion20261202.validation
for ubicacion in home settings; do
    for entrada in volumeDownKey deepDrop; do
        adb -s "$ANDROID_SERIAL" shell am instrument -w -r \
            -e volumeFloorLocation "$ubicacion" \
            -e volumeFloorBackgroundSource "$entrada" \
            -e class 'com.reproductor.audiolibros.PlaybackServiceInstrumentedTest#latencyScreenOnBackgroundVolumeFloor' \
            "$PAQUETE_VALIDACION/androidx.test.runner.AndroidJUnitRunner"
    done
done
```

- **Tecla de bajar.** Cada uno de los seis grupos contiene una pulsación aislada y dos
  seguidas. El runner registra el intervalo real entre envíos en `previousKeyGapUs`.
- **Bajada por software (`deepDrop`).** Cada grupo solicita una vez el nivel 1 mediante
  `setStreamVolume` con `flags=0`. Con el panel inicialmente cerrado, observa si permanece
  cerrado mientras Android recupera el 4. Al terminar, el runner comprueba que una subida
  a 5 se mantiene y que, en pausa, el nivel 1 permanece.

Comprueba que el runner termine con `OK (1 test)` en cada ensayo y que haya emitido
18 muestras de tecla o 6 de software. Para medir el intervalo entre los avisos del sistema,
lee el historial de AudioService en otro terminal al final de cada grupo, antes de que roten sus entradas.

```bash
adb -s "$ANDROID_SERIAL" shell dumpsys audio | grep 'sending VOLUME_CHANGED stream:STREAM_MUSIC '
```

Para cada pulsación, resta la hora del aviso `index:3 (was:4)` a la de `index:4 (was:3)`.
En `deepDrop` usa el par 4→1 y 1→4. Cuenta solamente pares nuevos del grupo, en orden,
y conserva como incompletas las muestras que carezcan de algún aviso. Este intervalo
describe el cambio de índice registrado por Android. El campo `elapsedUs` del runner
empieza antes de enviar la tecla o la orden de software e incluye el tiempo de observación.

Para comprobar la barra de HyperOS, calibra en pausa su posición visible en 3 y 4,
en el mismo fondo y orientación. Tras una ráfaga, captura el recorte de la barra mientras
siga abierta y consulta el índice multimedia antes y después de la captura. Registra el
caso «barra en 3, Android en 4» si ambas lecturas dan 4 y el dibujo coincide con la
referencia en 3. Una barra cerrada o en animación deja esa muestra visual inconclusa.
