FROM python:3.13-slim@sha256:168d3a5d10f2152f8e8d77b6843ac82c22a846cfefeef7afdf9aa630404e82a7
WORKDIR /app
COPY requirements.txt .
RUN python -m pip install --no-cache-dir --disable-pip-version-check --require-hashes -r requirements.txt
COPY service.py agent/service.py
USER 10001
ENV PYTHONDONTWRITEBYTECODE=1
ENTRYPOINT ["python", "-m", "uvicorn", "agent.service:service", "--factory", "--host", "0.0.0.0", "--no-access-log"]
