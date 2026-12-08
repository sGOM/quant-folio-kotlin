import { fireEvent, render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { ApiError } from "@/lib/api";
import { RequireAuth } from "../RequireAuth";

const { useCurrentUser, replace } = vi.hoisted(() => ({ useCurrentUser: vi.fn(), replace: vi.fn() }));
vi.mock("@/lib/useAuth", () => ({ useCurrentUser }));
vi.mock("next/navigation", () => ({ useRouter: () => ({ replace }) }));
vi.mock("@/components/AlertCenter", () => ({ AlertCenter: () => null }));

describe("RequireAuth", () => {
  beforeEach(() => vi.clearAllMocks());

  it("sends an expired session to login", () => {
    useCurrentUser.mockReturnValue({ isLoading: false, isError: true, error: new ApiError("자격 증명을 확인할 수 없습니다.", 401) });
    render(<RequireAuth>보호 화면</RequireAuth>);
    expect(replace).toHaveBeenCalledWith("/login");
    expect(screen.queryByText("보호 화면")).toBeNull();
  });

  it("keeps the user on the page with a retry when the server fails", () => {
    const refetch = vi.fn();
    useCurrentUser.mockReturnValue({ isLoading: false, isError: true, error: new ApiError("Internal Server Error", 500), refetch });
    render(<RequireAuth>보호 화면</RequireAuth>);
    expect(replace).not.toHaveBeenCalled();
    expect(screen.queryByText("보호 화면")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "다시 시도" }));
    expect(refetch).toHaveBeenCalled();
  });
});
