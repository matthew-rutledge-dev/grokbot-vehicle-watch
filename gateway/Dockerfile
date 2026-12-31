# vehicle-watch-gateway: VehicleWatch v1 auth gateway (grokbot-vehicle-watch main@7161056 contract)
FROM python:3.12-slim-bookworm@sha256:632b142d1919e68b62ff253ce73cec78dc0ea7ae7809f096f50e36311ac3d0b2

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    VWG_DATA_DIR=/data \
    VWG_HOST=0.0.0.0

RUN pip install --no-cache-dir "cryptography==44.0.0" \
    && groupadd --gid 10001 vwg \
    && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin vwg \
    && mkdir -p /data && chown 10001:10001 /data

WORKDIR /app
COPY gateway.py watch_ctl.py fleet_backend.py /app/

USER 10001:10001
EXPOSE 18443
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD ["python", "-c", "import urllib.request,sys; r=urllib.request.urlopen('http://127.0.0.1:18443/v1/health', timeout=3); sys.exit(0 if r.status==200 else 1)"]
CMD ["python", "/app/gateway.py"]
