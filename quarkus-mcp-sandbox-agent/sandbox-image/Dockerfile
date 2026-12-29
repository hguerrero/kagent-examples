# The tools image of the SandboxTemplate: the programs the agent's code can use.
#
# A sandbox has no network access unless an EgressPolicy allows it, so nothing can be installed
# at run time. Everything the code may import goes in here.
#
# kagent does not run this image's ENTRYPOINT or CMD. It starts its own guest process in it
# (the guest binary comes from the sandbox-guest image, not from here), and mounts a durable
# volume at /data, which hides anything this image has under /data. Install under /usr/local or /opt.
FROM python:3.13-slim

RUN pip install --no-cache-dir numpy pandas
