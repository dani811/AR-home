# Encontrar un objeto en una habitación (v1)

Objetivo: mapear una habitación, guardar dónde está un objeto, cerrar la app, volver otro día desde otro sitio y que la app señale el lugar.

## Decisión

Se mantiene ARCore para el movimiento y se sustituye ORB por **XFeat** (Apache-2.0) para reconocer la habitación. Todo se ejecuta en el móvil; no se sube ninguna imagen.

Medido con una captura real de 38 fotos, ubicando cada foto con las otras 37 (acierto: 20 cm y 5° respecto a ARCore):

| Método | Aciertos |
|---|---|
| ORB, código anterior | 13 / 38 |
| ORB, con puntos por foto y ventana de 10 | 21 / 38 |
| XFeat, con puntos por foto y ventana de 10 | 33 / 38 |

Las tres cifras salen de un prototipo en Python. El módulo `finder-core` se ha comprobado aparte: mapa con las fotos 0-24 y búsqueda con las 25-37. Una sola imagen llega a fallar 49 cm; combinando vistas el error queda en 8-9 cm.

**Límite de esta evidencia:** todas las fotos son de la misma sesión. Falta demostrar el regreso en otra sesión, otro día y con otra luz. Ese es el criterio de `mvp-viability-gate.md` (18 de 20) y la app lleva la cuenta en la pantalla de la habitación.

## Cómo funciona

1. **Captura** (`RoomCapture`): solo guarda fotos nuevas y quietas. Estima el arrastre con el giro, la velocidad y la exposición. Guía dos vueltas (frente y suelo), un anillo por vuelta. Verde es visto desde dos posiciones: girar sin desplazarse no da distancia. El techo no se pide: es liso y hace que ARCore se pierda.
   Cada foto se comprueba al momento (`LiveLinker`). El final del último tramo bueno queda dibujado en su sitio como guía. Si dos fotos seguidas no encajan se descartan, y si ARCore se pierde se enseña esa imagen para volver a ella. Un tramo nuevo pide tres vistas en común antes de darse por unido.
2. **Mapa** (`RoomMapBuilder`): cada foto conserva sus propios puntos 3D. No hay un tope común que se agote en las primeras fotos. Las fotos que miran a lo mismo se comparan aunque estén lejos en el orden, para unir el final de la vuelta con el principio.
   Si ARCore se pierde, puede volver con otras coordenadas. El mapa se parte donde las imágenes contradicen las posiciones y cada trozo se recoloca reconociéndolo en el resto; el que no se reconoce se descarta. En una cocina real la vuelta del suelo estaba 78 cm y 12° desplazada, y el objeto guardado aparecía a medio metro.
3. **Ubicación** (`RoomLocator`): elige las 8 fotos más parecidas y calcula la posición con PnP.
4. **Acuerdo** (`AlignmentTracker`): exige 3 vistas distintas que coincidan y las resuelve juntas. Repetir la misma vista no cuenta. Sin acuerdo no se muestra ninguna flecha.
5. **Guardar**: varias medidas en la cruz. Se prefiere profundidad, luego puntos, luego la superficie mapeada, y los planos solo si no hay otra cosa: miden lo que hay detrás.

## Módulos

- `finder-core`: Kotlin puro, sin Android ni ARCore. Se prueba en cualquier ordenador.
- `app/io.arhome.app`: pantallas, cámara y almacenamiento privado.
- `app/io.arhome.localizer`: localizador ORB anterior, accesible desde el inicio para comparar.

## Modo diagnóstico

Desactivado por defecto. La casilla del inicio registra cada sesión de cámara en el almacenamiento privado y **Exportar mapa y diagnóstico** lo añade al ZIP, en `diagnostics/`:

- `report.json`: móvil, versiones, puntos por foto, objetos, resultados y cierres inesperados.
- `<fecha>-<modo>/events.jsonl`: fotos aceptadas y descartadas, lecturas, acuerdo, medidas al guardar, flecha, respuestas y errores.
- `<fecha>-<modo>/NNN.jpg`: imágenes que vio el reconocedor, para repetir la lectura en un ordenador.

Guarda las 8 últimas sesiones de cada habitación y hasta 80 imágenes por sesión. Nada se envía solo. El ZIP contiene imágenes de la casa y no debe subirse a este repositorio.

## Prueba con una habitación real

Las fotos de casas no se suben a este repositorio, que es público. En local:

```bash
ARHOME_PRIVATE_MAP=/ruta/al/zip/descomprimido gradle :finder-core:test
```

## Regenerar los modelos

`python3 tools/export_xfeat_onnx.py --xfeat <clon de accelerated_features> --out app/src/main/assets`

## Pendiente

- Validar las 20 pruebas en sesiones nuevas.
- Varias habitaciones unidas y navegación entre ellas.
- Enviar los objetos al servidor y al recorrido virtual web.
