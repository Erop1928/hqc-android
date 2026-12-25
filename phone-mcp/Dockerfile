FROM python:3.12-slim
RUN pip install --no-cache-dir aiohttp==3.12.15
WORKDIR /app
COPY phone_mcp.py .
USER 10001
CMD ["python", "-u", "phone_mcp.py"]
