FROM python:3.12.10-slim-bookworm
WORKDIR /app
RUN useradd --system --uid 10002 payment && mkdir /data && chown payment /data
COPY provider.py .
USER payment
ENV PAYMENT_DB=/data/operations.sqlite3
EXPOSE 8090
CMD ["python", "-u", "provider.py"]
