Mapea una habitación con el móvil, guarda dónde está un objeto y vuelve a encontrarlo. Todo se procesa en el teléfono: no se sube ninguna imagen.

**Versión preliminar.** Compila y pasa las pruebas en emulador, pero la guía de cámara en vivo todavía no se ha validado en un móvil real.

## Novedades

- **Captura en cuadrícula:** dos filas, frente y suelo. Cada recuadro se completa al verlo desde dos sitios y, abajo, al unirlo con la fila de arriba.
- **Ajuste global del mapa:** coloca todas las fotos a la vez y solo se aplica si mejora en uniones reservadas.
- **Giroscopio:** indica hacia dónde volver cuando la cámara se pierde y detecta los saltos de ARCore.
- **Trozos recolocados mejor:** une tramos en todas direcciones, no solo con las fotos siguientes.
- **Los objetos guardados** se mueven con el mapa al volver a procesarlo.
- **Grabación opcional** de vídeo y sensores dentro del modo diagnóstico, desactivada por defecto.

## Instalación

Requiere Android 8 o superior, procesador arm64 y un móvil compatible con ARCore. Descarga `AR-Home-0.6.0.apk` y ábrelo en el móvil. Está firmado con una clave de desarrollo.

Más detalle en `docs/find-object-v1.md`. El reconocimiento usa XFeat (Apache-2.0).
