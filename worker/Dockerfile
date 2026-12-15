FROM python:3.13-alpine3.25@sha256:b47659d21a60135f52f162f9a9234784dcef99bdbaf6cd57c8486bfd0eddb29d
WORKDIR /app
COPY requirements.txt .
RUN python -m pip install --no-cache-dir --disable-pip-version-check --require-hashes -r requirements.txt \
    && python -m pip uninstall -y pip
COPY *.py worker/
USER 10001
ENV PYTHONDONTWRITEBYTECODE=1
ENTRYPOINT ["sh", "-ec", "PGPASSWORD=$(cat /run/secrets/db_worker); export PGPASSWORD; exec python -m worker.run"]
