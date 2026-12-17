FROM nginx:stable-alpine@sha256:83cc137be6094da4a311e2882a048eb15d463ff06250f4c05dd611d27468bdce
COPY dist/ /usr/share/nginx/html/
COPY edge.conf.template /etc/nginx/templates/default.conf.template
COPY proxy-headers.conf /etc/nginx/proxy-headers.conf
