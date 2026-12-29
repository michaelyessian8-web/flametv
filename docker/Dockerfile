# FlameTV virtual drive: serves the library folder over HTTP with
# single-Range support (streaming/seeking in FlameTV needs it).
# Uses server-tools/serve_library.py - stdlib http.server IGNORES Range.
# Inside the container it binds 0.0.0.0; exposure is controlled by the
# host port mapping in docker-compose.yml (bind the LAN IP there, e.g.
# "192.168.1.20:8000:8000", never port-forward to the internet).
FROM python:3.12-alpine

COPY server-tools/serve_library.py /serve_library.py
WORKDIR /library
EXPOSE 8000

# TCP-level check (an HTTP check would 401 when FLAMETV_PASSWORD is set)
HEALTHCHECK --interval=30s --timeout=5s --retries=3 \
  CMD python3 -c "import socket; socket.create_connection(('127.0.0.1', 8000), 2)"

CMD ["python3", "/serve_library.py", "--port", "8000", "--bind", "0.0.0.0", "--directory", "/library"]
