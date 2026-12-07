cmake_minimum_required(VERSION 3.22.1)
project("ltpserial")

add_library(ltpserial SHARED serial_port.cpp)
find_library(log-lib log)
target_link_libraries(ltpserial ${log-lib})
