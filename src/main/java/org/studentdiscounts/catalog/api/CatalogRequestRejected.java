package org.studentdiscounts.catalog.api;

public class CatalogRequestRejected extends RuntimeException {
  private final int status;
  private final String code;

  public CatalogRequestRejected(int status, String code) {
    super(code);
    this.status = status;
    this.code = code;
  }

  public int status() {
    return status;
  }

  public String code() {
    return code;
  }
}
