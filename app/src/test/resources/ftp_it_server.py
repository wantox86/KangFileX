"""Server FTP/FTPES/FTPS sementara untuk FtpAbortRealServerManualTest (butuh pyftpdlib + pyopenssl).

Argumen: mode(plain|ftpes|ftps) root [certfile keyfile]. User/password dari env KF_IT_USER/KF_IT_PASS.
Mencetak port di baris pertama stdout. Kanal data sengaja dibatasi lambat agar transfer bisa dihentikan di tengah.
"""
import os
import sys

from pyftpdlib.authorizers import DummyAuthorizer
from pyftpdlib.handlers import FTPHandler, ThrottledDTPHandler, TLS_DTPHandler, TLS_FTPHandler
from pyftpdlib.servers import FTPServer

mode, root = sys.argv[1], sys.argv[2]

authorizer = DummyAuthorizer()
authorizer.add_user(os.environ["KF_IT_USER"], os.environ["KF_IT_PASS"], root, perm="elradfmw")

if mode == "plain":
    base, dtp_base = FTPHandler, object
else:
    base, dtp_base = TLS_FTPHandler, TLS_DTPHandler


DTP_BASES = (ThrottledDTPHandler,) if dtp_base is object else (ThrottledDTPHandler, dtp_base)


class Dtp(*DTP_BASES):
    read_limit = 256 * 1024
    write_limit = 256 * 1024


class Handler(base):
    pass


if mode != "plain":
    Handler.certfile, Handler.keyfile = sys.argv[3], sys.argv[4]

if mode == "ftps":
    class Handler(Handler):  # TLS implisit: handshake dulu, baru banner 220.
        greeted = False

        def handle(self):
            self.secure_connection(self.get_ssl_context())

        def handle_ssl_established(self):
            if not self.greeted:
                self.greeted = True
                TLS_FTPHandler.handle(self)

Handler.authorizer = authorizer
Handler.dtp_handler = Dtp
server = FTPServer(("127.0.0.1", 0), Handler)
print(server.socket.getsockname()[1], flush=True)
server.serve_forever()
