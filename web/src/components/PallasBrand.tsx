interface WordmarkProps {
  className?: string;
}

/**
 * Pallas 定制古典建筑铭文字标（P Λ L L Λ S）：
 * 采用纯矢量光学字距修正路径，保证在任何操作系统下线条粗细与字距绝对一致。
 */
export function PallasWordmark({ className }: WordmarkProps) {
  return (
    <svg
      className={className}
      viewBox="202 58 474 86"
      fill="currentColor"
      aria-label="Pallas"
      role="img"
    >
      <path d="M 206 64 H 240 C 258 64 269 74 269 89 C 269 104 258 114 240 114 H 218 V 138 H 206 V 64 Z M 218 74 V 104 H 239 C 250 104 257 98 257 89 C 257 80 250 74 239 74 H 218 Z" />
      <path d="M 316 64 H 328 L 358 138 H 345 L 322 79 L 299 138 H 286 L 316 64 Z" />
      <path d="M 382 64 H 394 V 127 H 432 V 138 H 382 V 64 Z" />
      <path d="M 456 64 H 468 V 127 H 506 V 138 H 456 V 64 Z" />
      <path d="M 546 64 H 558 L 588 138 H 575 L 552 79 L 529 138 H 516 L 546 64 Z" />
      <path d="M 638 62 C 656 62 667 70 669 83 H 656 C 654 76 648 72 638 72 C 627 72 621 76 621 83 C 621 90 627 93 641 96 C 659 99 670 105 670 118 C 670 131 658 140 638 140 C 618 140 606 131 604 117 H 617 C 619 125 626 130 638 130 C 650 130 657 125 657 118 C 657 111 651 108 636 105 C 619 102 608 96 608 83 C 608 70 620 62 638 62 Z" />
    </svg>
  );
}
