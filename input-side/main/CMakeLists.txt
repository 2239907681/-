idf_component_register(SRCS "main.c" "hid_iface.c" "mouse_parser.c" "kbd_parser.c" "usb_watch.c" INCLUDE_DIRS "."
                       REQUIRES usb kmlink esp_driver_uart esp_driver_gpio esp_timer)
