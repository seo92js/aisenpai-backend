package com.seojs.aisenpai_backend.config;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 클라이언트 IP 결정.
 *
 * nginx(aisenpai-frontend/nginx.conf)는 X-Real-IP를 $remote_addr로 덮어쓰므로 신뢰할 수 있다.
 * 반면 X-Forwarded-For는 $proxy_add_x_forwarded_for로 "추가"만 하므로 첫 번째 값은 클라이언트가 임의로 지정할 수 있다.
 * (백엔드가 nginx 뒤에서만 접근 가능하다는 배포 구성을 전제로 한다)
 */
public final class ClientIpResolver {
    private static final int MAX_IP_LENGTH = 45;

    private ClientIpResolver() {
    }

    public static String resolve(HttpServletRequest request) {
        String realIp = request.getHeader("X-Real-IP");
        String ip = realIp != null && !realIp.isBlank() ? realIp.trim() : request.getRemoteAddr();
        if (ip != null && ip.length() > MAX_IP_LENGTH) {
            return ip.substring(0, MAX_IP_LENGTH);
        }
        return ip;
    }
}
