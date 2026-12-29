FROM quay.io/fedora/fedora:45
RUN dnf install -y python3 ca-certificates && dnf clean all
COPY --chmod=0644 review.py /opt/review.py
USER 65534:65534
ENTRYPOINT ["python3", "-IB", "/opt/review.py"]
