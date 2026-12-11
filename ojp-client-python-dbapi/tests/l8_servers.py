"""Dedicated local OJP processes for destructive failover tests."""

import socket
import subprocess
import tempfile

import grpc
from grpc_health.v1 import health_pb2, health_pb2_grpc


class Server:
    def __init__(self, jar, drivers):
        with socket.socket() as rpc, socket.socket() as metrics:
            rpc.bind(("127.0.0.1", 0))
            metrics.bind(("127.0.0.1", 0))
            port = rpc.getsockname()[1]
            metrics_port = metrics.getsockname()[1]
        self.endpoint = f"127.0.0.1:{port}"
        self.command = [
            "java", "-Duser.timezone=UTC", f"-Dojp.libs.path={drivers}",
            f"-Dojp.server.port={port}", f"-Dojp.prometheus.port={metrics_port}",
            "-jar", jar,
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
                with grpc.insecure_channel(self.endpoint) as channel:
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
