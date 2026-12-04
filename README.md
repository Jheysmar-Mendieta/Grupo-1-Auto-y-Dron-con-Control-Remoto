# Auto y Dron con Control Remoto - Grupo 1

Proyecto de 7mo Año Programacion (Ciclo 2026) para el control de un auto robot y un dron desde una aplicacion movil en Android.

## Integrantes - Grupo 1
* Onesti
* Silvero
* Mendieta

**Profesores:**
* Figueroa Hernan
* Piris Eduardo

---

## Descargar Aplicacion Android (APK)
* **[ControlAutoDron_Grupo1_IA_Pro.apk](APK/ControlAutoDron_Grupo1_IA_Pro.apk)** *(version con seguimiento de objetos mejorado MediaPipe + color, calibrado a 1 metro para personas)*
* **[ControlAutoDron_Grupo1.apk](APK/ControlAutoDron_Grupo1.apk)** *(version liviana original)*

## Documentacion (PDF)
* **[Informe Tecnico Proyecto Dron y Auto](Documentacion/Informe_Tecnico_Proyecto_Dron_y_Auto.pdf)**
* **[Manual de Usuario](Documentacion/Manual_de_Usuario.pdf)**
* **[Manual del Programador](Documentacion/Manual_del_Programador.pdf)**

---

## Carpetas del proyecto

* **`APK/`**: Instaladores de la app para Android y codigo fuente (`codigo_fuente_android/`).
* **`Auto/`**: Codigos para el auto robot:
  * `Arduino_Uno/auto_arduino/auto_arduino.ino`: Control de los 4 motores con puente H L298N, sensor ultrasonico HC-SR04 y servo de la camara a 45 grados.
  * `ESP32_CAM/auto_esp32cam/auto_esp32cam.ino`: Red Wi-Fi (`AutoRobot_Grupo1`), video en vivo y puente serial con el Arduino Uno.
  * `conexiones_auto.txt`: Resumen de pines conectados entre las placas.
* **`Dron/`**: Modulos de control del dron por Wi-Fi UDP, giroscopio, camara y seguimiento de objetos.
* **`Documentacion/`**: Informe tecnico, manual de usuario y manual del programador en PDF.
* **`hardware/`**: Esquema de pines y lista de componentes usados.
