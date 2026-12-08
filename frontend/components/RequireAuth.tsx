"use client";

import { useEffect } from "react";
import { useRouter } from "next/navigation";
import { useCurrentUser } from "@/lib/useAuth";
import { ApiError } from "@/lib/api";
import { AlertCenter } from "@/components/AlertCenter";

/**
 * 보호 콘텐츠 게이트. 세션 확인 전에는 로딩만 표시하고, 미인증(401)이면 /login 으로
 * 보낸 뒤 콘텐츠를 렌더하지 않는다. 서버 오류·네트워크 장애는 로그인 문제가 아니므로
 * 이 화면에 남아 다시 시도를 보인다. 인증된 경우에만 children 을 렌더한다.
 *
 * 실제 자원 보호는 백엔드 토큰 검증이 담당하며, 이 컴포넌트는 보호 화면의
 * 깜빡임/노출을 막아 UX 를 일원화한다.
 *
 * 인증된 화면에는 항상 엔진 실시간 알림 센터(AlertCenter)를 함께 마운트해,
 * 어느 보호 페이지에 있든 러너 실패·MDD 킬 등 알림을 놓치지 않게 한다.
 */
export function RequireAuth({ children }: { children: React.ReactNode }) {
  const router = useRouter();
  const { isLoading, isError, error, refetch } = useCurrentUser();
  const unauthenticated = isError && error instanceof ApiError && error.status === 401;

  useEffect(() => {
    if (unauthenticated) router.replace("/login");
  }, [unauthenticated, router]);

  if (isLoading) {
    return (
      <main className="flex min-h-screen items-center justify-center">
        <p className="text-neutral-400">불러오는 중…</p>
      </main>
    );
  }
  if (unauthenticated) {
    return <main className="min-h-screen" />;
  }
  if (isError) {
    return (
      <main className="flex min-h-screen flex-col items-center justify-center gap-3">
        <p className="text-neutral-400">서버에 연결할 수 없습니다.</p>
        <button type="button" className="text-sm underline" onClick={() => refetch()}>
          다시 시도
        </button>
      </main>
    );
  }
  return (
    <>
      {children}
      <AlertCenter />
    </>
  );
}
