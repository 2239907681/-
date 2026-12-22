idf_component_register(SRCS "main.c" "hid_iface.c" "iface_order.c" "mouse_parser.c" "kbd_parser.c" "usb_watch.c" INCLUDE_DIRS "."
                       REQUIRES usb kmlink esp_driver_uart esp_driver_gpio esp_timer)
# 略過擴展塢自帶的非鍵鼠設備，按父 Hub 和口號標記這次關口。
target_link_libraries(${COMPONENT_LIB} INTERFACE "-Wl,--wrap=usbh_dev_set_config_desc")
