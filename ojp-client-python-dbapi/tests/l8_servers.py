"""Dedicated local OJP processes for destructive failover tests."""

import socket
import subprocess
import tempfile
from pathlib import Path

import grpc
from grpc_health.v1 import health_pb2, health_pb2_grpc


class Server:
    def __init__(self, jar, drivers, tls_cert_dir=None):
        with socket.socket() as rpc, socket.socket() as metrics:
            rpc.bind(("127.0.0.1", 0))
            metrics.bind(("127.0.0.1", 0))
            port = rpc.getsockname()[1]
            metrics_port = metrics.getsockname()[1]
        self.endpoint = f"127.0.0.1:{port}"
        self.tls_cert_dir = tls_cert_dir
        self.command = [
            "java", "-Duser.timezone=UTC", f"-Dojp.libs.path={drivers}",
            f"-Dojp.server.port={port}", f"-Dojp.prometheus.port={metrics_port}",
            "-jar", jar,
        ]
        if tls_cert_dir:
            self.command[-2:-2] = [
                "-Dojp.server.tls.enabled=true",
                f"-Dojp.server.tls.keystore.path={tls_cert_dir}/server-keystore.p12",
                "-Dojp.server.tls.keystore.password=ojp-test-only",
                "-Dojp.server.tls.keystore.type=PKCS12",
                f"-Dojp.server.tls.truststore.path={tls_cert_dir}/server-truststore.p12",
                "-Dojp.server.tls.truststore.password=ojp-test-only",
                "-Dojp.server.tls.truststore.type=PKCS12",
                "-Dojp.server.tls.clientAuthRequired=true",
            ]
        self.process = None

    def __enter__(self):
        self.start()
        return self

    def __exit__(self, *exc_info):
        self.stop()

    def start(self):
        with tempfile.TemporaryFile() as log:
            self.process = subprocess.Popen(self.command, stdout=log, stderr=subprocess.STDOUT)
            try:
                if self.tls_cert_dir:
                    cert_dir = Path(self.tls_cert_dir)
                    credentials = grpc.ssl_channel_credentials(
                        root_certificates=(cert_dir / "server-cert.pem").read_bytes(),
                        private_key=(cert_dir / "client-key.pem").read_bytes(),
                        certificate_chain=(cert_dir / "client-cert.pem").read_bytes(),
                    )
                    channel_context = grpc.secure_channel(self.endpoint, credentials)
                else:
                    channel_context = grpc.insecure_channel(self.endpoint)
                with channel_context as channel:
                    grpc.channel_ready_future(channel).result(timeout=30)
                    response = health_pb2_grpc.HealthStub(channel).Check(
                        health_pb2.HealthCheckRequest(), timeout=5,
                    )
                    if response.status != health_pb2.HealthCheckResponse.SERVING:
                        raise RuntimeError("OJP server did not become healthy")
            except (grpc.FutureTimeoutError, grpc.RpcError, RuntimeError) as error:
                self.stop()
                log.seek(0)
                raise RuntimeError(log.read().decode(errors="replace")) from error

    def stop(self):
        if self.process is not None:
            self.process.kill()
            self.process.wait(timeout=10)
            self.process = None
