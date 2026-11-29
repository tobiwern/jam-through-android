cmake_minimum_required(VERSION 3.22.1)
project(jamthrough LANGUAGES CXX)

find_package(oboe REQUIRED CONFIG)

add_library(jamthrough SHARED monitor_engine.cpp)
target_link_libraries(jamthrough oboe::oboe log)
