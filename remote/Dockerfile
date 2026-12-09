FROM python:3.13-slim
RUN pip install --no-cache-dir 'aiohttp>=3.12,<4' && useradd --system --create-home signal
WORKDIR /app
COPY signaling.py invites.py ./
USER signal
EXPOSE 8788
CMD ["python", "signaling.py"]
